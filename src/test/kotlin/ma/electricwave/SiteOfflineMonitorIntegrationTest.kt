package ma.electricwave

import com.sun.net.httpserver.HttpServer
import ma.electricwave.domain.Alarm
import ma.electricwave.domain.AlarmKind
import ma.electricwave.repository.AlarmRepository
import ma.electricwave.service.SiteMonitorService
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The offline alarm, end to end: the real [SiteMonitorService.sweep] against a stand-in for
 * Emoncms whose feeds are as old as the test says, and the alarm rows that come out.
 *
 * Own context, like [SitePhaseMonitorIntegrationTest], because it enables monitoring and points it
 * at its own fake Emoncms.
 */
@SpringBootTest(
    properties = [
        "app.mail.enabled=false",
        "app.auth.expose-verification-code=true",

        // Sweeps are driven by the test; the scheduler's own ticks are pushed far out.
        "app.monitor.enabled=true",
        "app.monitor.interval=PT1H",
        "app.monitor.default-max-power=142000",
        "app.monitor.default-min-voltage=210",
        "app.monitor.default-offline-after=10",

        "app.rate-limit.login-ip-per-minute=1000",
        "app.rate-limit.login-email-per-minute=1000",
        "app.rate-limit.register-ip-per-hour=1000",
        "app.rate-limit.verify-ip-per-10-minutes=1000",
        "app.rate-limit.resend-email-per-10-minutes=1000",
        "app.rate-limit.resend-ip-per-hour=1000",
        "app.rate-limit.refresh-ip-per-minute=1000",
        "app.rate-limit.google-ip-per-10-minutes=1000",
        "app.rate-limit.claim-per-user-per-minute=1000",
        "app.rate-limit.claim-per-ip-per-minute=1000",
        "app.rate-limit.forgot-per-email-per-hour=1000",
        "app.rate-limit.forgot-per-ip-per-hour=1000",
        "app.rate-limit.reset-per-ip-per-10-minutes=1000",
        "app.rate-limit.change-password-per-user-per-10-minutes=1000"
    ]
)
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration::class)
class SiteOfflineMonitorIntegrationTest : ApiTestSupport() {

    @Autowired
    private lateinit var monitor: SiteMonitorService

    @Autowired
    private lateinit var alarms: AlarmRepository

    /** Leaves every site in this context fresh and closed, whatever a test did. */
    @AfterEach
    fun backOnline() {
        emoncms.lastDataAgo(Duration.ZERO)
        monitor.sweep()
    }

    @Test
    fun `a silent site alarms once past the limit and clears when data returns`() {
        val keyId = createAccessKey(uniqueResource(), uniqueKey())

        // Seven minutes without data: within the ten-minute default.
        emoncms.lastDataAgo(Duration.ofMinutes(7))
        monitor.sweep()
        assertEquals(0, openOffline(keyId))

        // Twelve minutes: offline.
        emoncms.lastDataAgo(Duration.ofMinutes(12))
        monitor.sweep()
        val alarm = openAlarm(keyId)
        assertEquals(10.0, alarm.threshold)
        assertEquals(12.0, alarm.value, 0.1)

        // Data again: it clears, and the history keeps it.
        emoncms.lastDataAgo(Duration.ZERO)
        monitor.sweep()
        assertEquals(0, openOffline(keyId))
        assertEquals(1, offlineRows(keyId).count { !it.isActive })

        // Power and voltage were healthy throughout, so nothing else was raised.
        assertEquals(0, alarmsFor(keyId).count { it.kind != AlarmKind.OFFLINE })
    }

    @Test
    fun `repeated sweeps while offline raise it only once`() {
        val keyId = createAccessKey(uniqueResource(), uniqueKey())

        emoncms.lastDataAgo(Duration.ofMinutes(12))
        repeat(3) { monitor.sweep() }
        // Hours later, past stale-after, the site is still the same outage.
        emoncms.lastDataAgo(Duration.ofHours(3))
        repeat(3) { monitor.sweep() }

        assertEquals(1, offlineRows(keyId).size)
        assertEquals(1, openOffline(keyId))
    }

    @Test
    fun `the limit is set by an admin and the switch closes what it had open`() {
        val keyId = createAccessKey(uniqueResource(), uniqueKey())
        val auth = "Bearer ${adminLogin().accessToken}"

        // Not positive: refused.
        mockMvc.perform(
            put("/api/admin/alarms/offline-limits/$keyId")
                .header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"offlineAfter":0}""")
        ).andExpect(status().isBadRequest)

        // Twenty minutes for this site.
        mockMvc.perform(
            put("/api/admin/alarms/offline-limits/$keyId")
                .header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"offlineAfter":20}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.offlineAfter").value(20.0))
            .andExpect(jsonPath("$.offlineEnabled").value(true))

        // Twelve minutes is within this site's limit; twenty-five is past it.
        emoncms.lastDataAgo(Duration.ofMinutes(12))
        monitor.sweep()
        assertEquals(0, openOffline(keyId))
        emoncms.lastDataAgo(Duration.ofMinutes(25))
        monitor.sweep()
        assertEquals(20.0, openAlarm(keyId).threshold)

        // Switched off: what it had open closes and nothing reopens it.
        mockMvc.perform(
            put("/api/admin/alarms/switches/$keyId")
                .header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"offlineEnabled":false}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.offlineEnabled").value(false))
            .andExpect(jsonPath("$.offlineAfter").value(20.0))
        monitor.sweep()
        monitor.sweep()
        assertEquals(0, openOffline(keyId))

        // Back on: judged again with the limit it kept.
        mockMvc.perform(
            put("/api/admin/alarms/switches/$keyId")
                .header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"offlineEnabled":true}""")
        ).andExpect(status().isOk)
        monitor.sweep()
        assertEquals(1, openOffline(keyId))

        // Disabled with a null limit: closed again.
        mockMvc.perform(
            put("/api/admin/alarms/offline-limits/$keyId")
                .header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"offlineAfter":null}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.offlineAfter").doesNotExist())
        monitor.sweep()
        assertEquals(0, openOffline(keyId))
    }

    @Test
    fun `a client sees the limit and can switch it, but cannot change the limit`() {
        val resource = uniqueResource()
        val emoncmsKey = uniqueKey()
        createAccessKey(resource, emoncmsKey)
        val client = clientWithClaim(emoncmsKey)

        mockMvc.perform(
            get("/api/me/alarms/thresholds").header(HttpHeaders.AUTHORIZATION, "Bearer $client")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].offlineAfter").value(10.0))
            .andExpect(jsonPath("$[0].offlineEnabled").value(true))

        mockMvc.perform(
            put("/api/me/alarms/switches/$resource")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $client")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"offlineEnabled":false}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.offlineEnabled").value(false))

        // The admin endpoint is admin-only.
        mockMvc.perform(
            put("/api/admin/alarms/offline-limits/1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $client")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"offlineAfter":5}""")
        ).andExpect(status().isForbidden)
    }

    /** A new verified client that has claimed the site with [emoncmsKey]; returns its access token. */
    private fun clientWithClaim(emoncmsKey: String): String {
        val email = "offline-${UUID.randomUUID().toString().substring(0, 8)}@example.com"
        registerAndVerify(email)
        val token = login(email).accessToken
        mockMvc.perform(
            post("/api/me/keys")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"key":"$emoncmsKey"}""")
        ).andExpect(status().isCreated)
        return token
    }

    private fun alarmsFor(keyId: Long): List<Alarm> =
        alarms.findAll().filter { it.accessKeyId == keyId }

    private fun offlineRows(keyId: Long): List<Alarm> =
        alarmsFor(keyId).filter { it.kind == AlarmKind.OFFLINE }

    private fun openOffline(keyId: Long): Int =
        offlineRows(keyId).count { it.isActive }

    private fun openAlarm(keyId: Long): Alarm =
        offlineRows(keyId).single { it.isActive }

    private fun uniqueResource(): String =
        "offline-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun uniqueKey(): String =
        UUID.randomUUID().toString().replace("-", "")

    companion object {
        private val emoncms = AgedFeedEmoncms()

        @JvmStatic
        @DynamicPropertySource
        fun emoncmsProperties(registry: DynamicPropertyRegistry) {
            registry.add("app.monitor.emoncms-base-url") { emoncms.baseUrl }
        }

        @JvmStatic
        @AfterAll
        fun stopEmoncms() {
            emoncms.stop()
        }
    }
}

/**
 * A stand-in for Emoncms's feed list whose power and voltage readings are as old as the test says.
 * The values themselves are healthy, so only the offline check has anything to say.
 */
internal class AgedFeedEmoncms {

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    @Volatile
    private var age: Duration = Duration.ZERO

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/feed/list.json") { exchange ->
            // Timestamped when served, so the age is what the sweep sees.
            val time = Instant.now().minus(age).epochSecond
            val body = """[{"id":"1","name":"PT","value":"3000.0","time":$time},""" +
                """{"id":"2","name":"VS","value":"230.0","time":$time}]"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    fun lastDataAgo(age: Duration) {
        this.age = age
    }

    fun stop() {
        server.stop(0)
    }
}
