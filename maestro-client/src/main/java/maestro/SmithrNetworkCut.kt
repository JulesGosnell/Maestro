package maestro

import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * smithr: `setAirplaneMode` is the lease's per-lease network cut (smithr#974).
 *
 * Airplane ON  => POST <granter>/api/leases/<id>/network {"state":"offline"}
 * Airplane OFF => POST <granter>/api/leases/<id>/network {"state":"online"}
 *
 * The lease id and the GRANTING control plane's URL are INJECTED by the sidecar
 * (SMITHR_LEASE_ID / SMITHR_GRANTER_URL, read from the proxy's lease.env). They
 * are never guessed: a wrong id cuts another device. Absent => the step FAILS.
 *
 * norn#518: a 503 whose JSON body has error="draining" means that member is
 * shutting down and asks us to use another member (smithr#1132). smithr names
 * the other live members in that 503 (body "members", or the X-Smithr-Members
 * header when the body will not parse; smithr#1759). The same POST goes to the
 * granter, then to each member the 503s name, then to SMITHR_MEMBERS (optional,
 * comma-separated base URLs): at most once each, no sleep, same timeouts. Every
 * other answer, a non-draining 503 included, stays final. No untried member
 * known => the step FAILS listing every refusal.
 *
 * Success is ONLY verify.status == VERIFIED. UNVERIFIED, FAILED and any non-2xx
 * fail the step with the response body in the message.
 */
class SmithrNetworkCutException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

object SmithrNetworkCut {

    const val LEASE_ID_ENV = "SMITHR_LEASE_ID"
    const val GRANTER_URL_ENV = "SMITHR_GRANTER_URL"
    const val MEMBERS_ENV = "SMITHR_MEMBERS"

    /** What THIS process last set and smithr VERIFIED. true = offline. */
    @Volatile
    var offline: Boolean = false
        private set

    @Volatile
    private var hookInstalled = false

    // Seams for the test harness only.
    var env: (String) -> String? = System::getenv
    var timeout: Duration = Duration.ofSeconds(120)
    var log: (String) -> Unit = { System.err.println(it) }

    @Synchronized
    fun set(airplaneOn: Boolean) {
        val state = if (airplaneOn) "offline" else "online"
        val leaseId = env(LEASE_ID_ENV)?.trim().orEmpty()
        val granter = env(GRANTER_URL_ENV)?.trim()?.trimEnd('/').orEmpty()
        if (leaseId.isEmpty()) {
            throw SmithrNetworkCutException("setAirplaneMode: no smithr lease id injected ($LEASE_ID_ENV unset)")
        }
        if (granter.isEmpty()) {
            throw SmithrNetworkCutException("setAirplaneMode: no smithr control-plane URL injected ($GRANTER_URL_ENV unset)")
        }
        fun norm(u: String) = u.trim().trimEnd('/')
        val envRaw = env(MEMBERS_ENV)?.takeIf { it.isNotBlank() }
        val envMembers = envRaw?.split(',')?.map(::norm)?.filter { it.isNotEmpty() }.orEmpty()
        val named = ArrayDeque(listOf(granter))
        val seen = mutableSetOf<String>()
        val refusals = mutableListOf<String>()
        fun next(): String? =
            generateSequence { named.removeFirstOrNull() }.firstOrNull { it !in seen }
                ?: envMembers.firstOrNull { it !in seen }
        while (true) {
            val member = next() ?: throw SmithrNetworkCutException(
                "setAirplaneMode($state): no other smithr member is known (the draining 503s named no untried " +
                    "member and SMITHR_MEMBERS is ${if (envRaw == null) "unset" else "exhausted: $envRaw"}); " +
                    "${refusals.size} member(s) refused:\n  " + refusals.joinToString("\n  ")
            )
            seen += member
            val url = "$member/api/leases/$leaseId/network"
            val response = try {
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build().send(
                    HttpRequest.newBuilder(URI.create(url))
                        .timeout(timeout)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"$state\"}"))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            } catch (e: Exception) {
                throw SmithrNetworkCutException("setAirplaneMode($state): POST $url failed: ${e.message}", e)
            }
            val body = response.body().orEmpty()
            val tree = runCatching { ObjectMapper().readTree(body) }.getOrNull()?.takeIf { it.isObject }
            val draining = response.statusCode() == 503 && (
                tree?.path("error")?.asText("") == "draining" ||
                    (tree == null && response.headers().firstValue("X-Smithr-Draining").isPresent)
                )
            if (draining) {
                refusals += "$member -> HTTP 503 draining: $body"
                val more = tree?.path("members")?.takeIf { it.isArray }?.map { it.asText("") }
                    ?: response.headers().firstValue("X-Smithr-Members").orElse("").split(',')
                named.addAll(more.map(::norm).filter { it.isNotEmpty() })
                log("[smithr] setAirplaneMode($state): $member is draining (HTTP 503); trying another member")
                continue
            }
            val verify = tree?.path("verify")?.path("status")?.asText("").orEmpty()
            if (response.statusCode() !in 200..299 || verify != "VERIFIED") {
                throw SmithrNetworkCutException(
                    "setAirplaneMode($state): smithr did not VERIFY the cut " +
                        "(HTTP ${response.statusCode()}, verify.status=${verify.ifEmpty { "<none>" }}) POST $url -> $body"
                )
            }
            log("[smithr] setAirplaneMode($state): answered by $member (HTTP ${response.statusCode()}, VERIFIED)")
            break
        }
        offline = airplaneOn
        if (airplaneOn && !hookInstalled) {
            hookInstalled = true
            Runtime.getRuntime().addShutdownHook(Thread { restoreIfOffline() })
        }
    }

    /** A journey that dies offline must still end ONLINE. Never throws. */
    fun restoreIfOffline() {
        if (!offline) return
        runCatching { set(false) }.onFailure {
            System.err.println("[smithr] restoring lease network to online FAILED (lease release will restore it): ${it.message}")
        }
    }
}
