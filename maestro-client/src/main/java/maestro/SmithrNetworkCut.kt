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
 * shutting down and asks us to use another member (smithr#1132). The same POST
 * then goes to each other member of SMITHR_MEMBERS (comma-separated base URLs;
 * default DEFAULT_MEMBERS), at most once each, no sleep, same timeouts. Every
 * other answer, a non-draining 503 included, stays final. smithr publishes no
 * member list to clients, so the list is configured, not discovered.
 *
 * Success is ONLY verify.status == VERIFIED. UNVERIFIED, FAILED and any non-2xx
 * fail the step with the response body in the message.
 */
class SmithrNetworkCutException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

object SmithrNetworkCut {

    const val LEASE_ID_ENV = "SMITHR_LEASE_ID"
    const val GRANTER_URL_ENV = "SMITHR_GRANTER_URL"
    const val MEMBERS_ENV = "SMITHR_MEMBERS"
    const val DEFAULT_MEMBERS = "http://192.168.0.201:7070,http://192.168.0.202:7070,http://192.168.0.203:7070"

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
        val members = (env(MEMBERS_ENV)?.takeIf { it.isNotBlank() } ?: DEFAULT_MEMBERS)
            .split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
        val order = (listOf(granter) + members).distinct()
        val refusals = mutableListOf<String>()
        for (member in order) {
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
            val tree = runCatching { ObjectMapper().readTree(body) }.getOrNull()
            if (response.statusCode() == 503 && tree?.path("error")?.asText("") == "draining") {
                refusals += "$member -> HTTP 503 draining: $body"
                log("[smithr] setAirplaneMode($state): $member is draining (HTTP 503); trying the next member")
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
            refusals.clear()
            break
        }
        if (refusals.isNotEmpty()) {
            throw SmithrNetworkCutException(
                "setAirplaneMode($state): every smithr member is draining (${refusals.size} tried):\n  " +
                    refusals.joinToString("\n  ")
            )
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
