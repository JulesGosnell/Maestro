package maestro

import com.google.common.truth.Truth.assertThat
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy
import java.net.InetSocketAddress

/**
 * smithr#974: setAirplaneMode -> the lease's network cut. A fake smithr control
 * plane records every request and answers with whatever the test scripts.
 */
class SmithrNetworkCutTest {

    data class Req(val method: String, val path: String, val contentType: String?, val body: String)

    private lateinit var server: HttpServer
    private val requests = mutableListOf<Req>()
    private var replyStatus = 200
    private var replyBody = """{"network":"offline","verify":{"status":"VERIFIED","probes":[]}}"""
    private var envMap = mutableMapOf<String, String>()

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            requests += Req(
                ex.requestMethod, ex.requestURI.path,
                ex.requestHeaders.getFirst("Content-Type"),
                ex.requestBody.readBytes().decodeToString(),
            )
            val bytes = replyBody.toByteArray()
            ex.sendResponseHeaders(replyStatus, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        envMap = mutableMapOf(
            "SMITHR_LEASE_ID" to "lease-abc-123",
            "SMITHR_GRANTER_URL" to "http://127.0.0.1:${server.address.port}/",
        )
        SmithrNetworkCut.env = { envMap[it] }
        // Clean slate: force the recorded state back to online via a VERIFIED call.
        SmithrNetworkCut.restoreIfOffline()
        requests.clear()
    }

    @AfterEach
    fun tearDown() {
        replyStatus = 200
        replyBody = """{"network":"online","verify":{"status":"VERIFIED"}}"""
        SmithrNetworkCut.restoreIfOffline()
        server.stop(0)
        SmithrNetworkCut.env = System::getenv
    }

    @Test
    fun `airplane ON posts offline to the injected lease on the injected granter`() {
        SmithrNetworkCut.set(true)
        assertThat(requests).containsExactly(
            Req("POST", "/api/leases/lease-abc-123/network", "application/json", """{"state":"offline"}""")
        )
        assertThat(SmithrNetworkCut.offline).isTrue()
    }

    @Test
    fun `airplane OFF posts online`() {
        SmithrNetworkCut.set(true)
        requests.clear()
        replyBody = """{"network":"online","verify":{"status":"VERIFIED"}}"""
        SmithrNetworkCut.set(false)
        assertThat(requests.single().body).isEqualTo("""{"state":"online"}""")
        assertThat(SmithrNetworkCut.offline).isFalse()
    }

    @Test
    fun `missing lease id FAILS and sends nothing`() {
        envMap.remove("SMITHR_LEASE_ID")
        val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
        assertThat(e.message).contains("setAirplaneMode: no smithr lease id injected")
        assertThat(requests).isEmpty()
    }

    @Test
    fun `blank lease id FAILS`() {
        envMap["SMITHR_LEASE_ID"] = "  "
        assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
        assertThat(requests).isEmpty()
    }

    @Test
    fun `missing granter url FAILS and sends nothing`() {
        envMap.remove("SMITHR_GRANTER_URL")
        val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
        assertThat(e.message).contains("no smithr control-plane URL injected")
        assertThat(requests).isEmpty()
    }

    @Test
    fun `UNVERIFIED on 200 FAILS with the body`() {
        replyBody = """{"network":"offline","verify":{"status":"UNVERIFIED","probes":["unreadable"]}}"""
        val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
        assertThat(e.message).contains("UNVERIFIED")
        assertThat(e.message).contains("unreadable")
        assertThat(SmithrNetworkCut.offline).isFalse()
    }

    @Test
    fun `FAILED 502 FAILS with the body`() {
        replyStatus = 502
        replyBody = """{"network":"offline","verify":{"status":"FAILED","probes":["still answers"]}}"""
        val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
        assertThat(e.message).contains("HTTP 502")
        assertThat(e.message).contains("still answers")
    }

    @Test
    fun `421 wrong instance FAILS naming the granter, never retries elsewhere`() {
        replyStatus = 421
        replyBody = """{"error":"wrong_instance","granted_by":"prognathodon"}"""
        val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
        assertThat(e.message).contains("prognathodon")
        assertThat(requests).hasSize(1)
    }

    @Test
    fun `501 physical FAILS`() {
        replyStatus = 501
        replyBody = """{"error":"not_supported"}"""
        assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
    }

    @Test
    fun `non-2xx even with a VERIFIED body FAILS`() {
        replyStatus = 500
        assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
    }

    @Test
    fun `non-JSON body FAILS`() {
        replyBody = "<html>proxy error</html>"
        val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
        assertThat(e.message).contains("proxy error")
    }

    @Test
    fun `unreachable granter FAILS`() {
        envMap["SMITHR_GRANTER_URL"] = "http://127.0.0.1:1"
        assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
    }

    // ── norn#518: follow the drain redirect (503 error=draining) ────────────

    private val DRAINING = """{"error":"draining","message":"Retry on another member"}"""
    private val OK = """{"network":"offline","verify":{"status":"VERIFIED"}}"""
    private val extra = mutableListOf<HttpServer>()
    private val hits = mutableListOf<String>()

    /** A fake member answering [status]/[body]; returns its base URL. */
    private fun member(name: String, status: Int, body: String): String = member(name, status) { body }

    /** A fake member whose body (and headers) are computed per request, so it can name members started later. */
    private fun member(
        name: String, status: Int,
        headers: () -> Map<String, String> = { emptyMap() }, body: () -> String,
    ): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex ->
            ex.requestBody.readBytes(); hits += name
            headers().forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            val b = body().toByteArray()
            ex.sendResponseHeaders(status, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        s.start(); extra += s
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun drainingNaming(vararg members: String) =
        """{"error":"draining","message":"Retry on another member","members":[${members.joinToString(",") { "\"$it\"" }}]}"""

    /** granter only, SMITHR_MEMBERS unset unless [envMembers] given. */
    private fun withGranter(granter: String, envMembers: String? = null, block: () -> Unit) {
        envMap["SMITHR_GRANTER_URL"] = granter
        if (envMembers != null) envMap["SMITHR_MEMBERS"] = envMembers else envMap.remove("SMITHR_MEMBERS")
        try { block() } finally {
            envMap["SMITHR_GRANTER_URL"] = "http://127.0.0.1:${server.address.port}/"
            envMap.remove("SMITHR_MEMBERS")
            extra.forEach { it.stop(0) }; extra.clear()
        }
    }

    @Test
    fun `members from the draining body - peer OK succeeds`() {
        var b = ""
        val a = member("a", 503) { drainingNaming("$b/") }
        b = member("b", 200, OK)
        withGranter(a) {
            SmithrNetworkCut.set(true)
            assertThat(hits).containsExactly("a", "b").inOrder()
            assertThat(SmithrNetworkCut.offline).isTrue()
        }
    }

    @Test
    fun `empty members and no SMITHR_MEMBERS FAILS loudly - no other member known`() {
        val a = member("a", 503, drainingNaming())
        withGranter(a) {
            val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
            assertThat(e.message).contains("no other smithr member is known")
            assertThat(e.message).contains("SMITHR_MEMBERS is unset")
            assertThat(e.message).contains("$a -> HTTP 503 draining")
            assertThat(hits).containsExactly("a")
        }
    }

    @Test
    fun `two members draining and naming each other - each called once then FAIL`() {
        var b = ""
        lateinit var a: String
        a = member("a", 503) { drainingNaming(b) }
        b = member("b", 503) { drainingNaming(a) }
        withGranter(a) {
            val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
            assertThat(hits).containsExactly("a", "b").inOrder()
            assertThat(e.message).contains("$a -> HTTP 503 draining")
            assertThat(e.message).contains("$b -> HTTP 503 draining")
        }
    }

    @Test
    fun `members from X-Smithr-Members header when the body will not parse`() {
        var b = ""
        val a = member("a", 503, { mapOf("X-Smithr-Draining" to "1", "X-Smithr-Members" to "$b/, $b") }) { "<html>draining</html>" }
        b = member("b", 200, OK)
        withGranter(a) {
            SmithrNetworkCut.set(true)
            assertThat(hits).containsExactly("a", "b").inOrder()
        }
    }

    @Test
    fun `SMITHR_MEMBERS is tried after the body's members`() {
        var b = ""
        val a = member("a", 503) { drainingNaming(b) }
        b = member("b", 503, drainingNaming())
        val c = member("c", 200, OK)
        withGranter(a, envMembers = "$c,$a") {
            SmithrNetworkCut.set(true)
            assertThat(hits).containsExactly("a", "b", "c").inOrder()
        }
    }

    private fun withMembers(granter: String, vararg others: String, block: () -> Unit) {
        envMap["SMITHR_GRANTER_URL"] = granter
        envMap["SMITHR_MEMBERS"] = (listOf(granter) + others).joinToString(",")
        try { block() } finally {
            envMap["SMITHR_GRANTER_URL"] = "http://127.0.0.1:${server.address.port}/"
            envMap.remove("SMITHR_MEMBERS")
            extra.forEach { it.stop(0) }; extra.clear()
        }
    }

    @Test
    fun `draining granter then OK on a peer succeeds and logs the peer`() {
        val logs = mutableListOf<String>()
        SmithrNetworkCut.log = { logs += it }
        try {
            val a = member("a", 503, DRAINING); val b = member("b", 200, OK)
            withMembers(a, b) {
                SmithrNetworkCut.set(true)
                assertThat(hits).containsExactly("a", "b").inOrder()
                assertThat(SmithrNetworkCut.offline).isTrue()
                assertThat(logs.joinToString("\n")).contains("answered by $b")
            }
        } finally { SmithrNetworkCut.log = { System.err.println(it) } }
    }

    @Test
    fun `all members draining FAILS naming every member and its answer`() {
        val a = member("a", 503, DRAINING); val b = member("b", 503, DRAINING); val c = member("c", 503, DRAINING)
        withMembers(a, b, c) {
            val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
            assertThat(e.message).contains("no other smithr member is known")
            listOf(a, b, c).forEach { assertThat(e.message).contains("$it -> HTTP 503 draining") }
            assertThat(SmithrNetworkCut.offline).isFalse()
        }
    }

    @Test
    fun `non-draining 503 is final with zero further calls`() {
        val a = member("a", 503, """{"error":"overloaded"}"""); val b = member("b", 200, OK)
        withMembers(a, b) {
            val e = assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
            assertThat(e.message).contains("HTTP 503")
            assertThat(hits).containsExactly("a")
        }
    }

    @Test
    fun `500 is final with zero further calls`() {
        val a = member("a", 500, DRAINING); val b = member("b", 200, OK)
        withMembers(a, b) {
            assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
            assertThat(hits).containsExactly("a")
        }
    }

    @Test
    fun `no member is called twice even when listed twice`() {
        val a = member("a", 503, DRAINING); val b = member("b", 503, DRAINING)
        withMembers(a, b, "$a/", b) {
            assertThrows<SmithrNetworkCutException> { SmithrNetworkCut.set(true) }
            assertThat(hits).containsExactly("a", "b").inOrder()
        }
    }

    // ── Wiring through maestro.Maestro, both platforms' entry point ──────────

    private val driverCalls = mutableListOf<String>()
    private fun fakeDriver(): Driver = Proxy.newProxyInstance(
        Driver::class.java.classLoader, arrayOf(Driver::class.java)
    ) { _, m, _ ->
        driverCalls += m.name
        when (m.returnType) {
            java.lang.Boolean.TYPE -> false
            else -> null
        }
    } as Driver

    @Test
    fun `Maestro setAirplaneModeState goes to smithr, never to the driver`() {
        val maestro = Maestro(fakeDriver())
        maestro.setAirplaneModeState(true)
        assertThat(requests.single().body).isEqualTo("""{"state":"offline"}""")
        assertThat(maestro.isAirplaneModeEnabled()).isTrue()
        assertThat(driverCalls).doesNotContain("setAirplaneMode")
        assertThat(driverCalls).doesNotContain("isAirplaneModeEnabled")
    }

    @Test
    fun `Maestro close restores ONLINE when the session left it offline`() {
        val maestro = Maestro(fakeDriver())
        maestro.setAirplaneModeState(true)
        requests.clear()
        replyBody = """{"network":"online","verify":{"status":"VERIFIED"}}"""
        maestro.close()
        assertThat(requests.single().body).isEqualTo("""{"state":"online"}""")
        assertThat(driverCalls).contains("close")
    }

    @Test
    fun `Maestro close sends nothing when the session never went offline`() {
        Maestro(fakeDriver()).close()
        assertThat(requests).isEmpty()
    }
}
