package ma.electricwave

import com.sun.net.httpserver.HttpServer
import ma.electricwave.domain.Alarm
import ma.electricwave.domain.AlarmKind
import ma.electricwave.domain.AlarmThreshold
import ma.electricwave.repository.AlarmRepository
import ma.electricwave.repository.AlarmThresholdRepository
import ma.electricwave.service.SiteMonitorService
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The monitor's sweep, end to end: feeds in, alarm rows out.
 *
 * The phase arithmetic and the raise/clear decision are unit tested on their own, but neither
 * shows the wiring - that the feed names reach the right phase, that each window raises its own
 * alarm, and that a stale phase or a switched-off window does what it should. This runs the real
 * [SiteMonitorService.sweep] against a stand-in for Emoncms, serving whatever feed list the test
 * sets, and reads back what was recorded.
 *
 * It enables monitoring on purpose, which the other test classes do not, so it cannot share their
 * configuration: it has its own context.
 */
@SpringBootTest(
    properties = [
        "app.mail.enabled=false",
        "app.auth.expose-verification-code=true",

        // Monitoring runs for real here. The scheduler's own ticks are pushed far out, because each
        // step below calls sweep() itself and the outcome has to be deterministic.
        "app.monitor.enabled=true",
        "app.monitor.interval=PT1H",
        "app.monitor.default-max-power=142000",
        "app.monitor.default-min-voltage=230",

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
class SitePhaseMonitorIntegrationTest : ApiTestSupport() {

    @Autowired
    private lateinit var monitor: SiteMonitorService

    @Autowired
    private lateinit var alarms: AlarmRepository

    @Autowired
    private lateinit var thresholds: AlarmThresholdRepository

    @Test
    fun `the sweep raises, escalates, clears and holds phase alarms as the feeds say`() {
        val keyId = createAccessKey(uniqueResource(), uniqueKey())

        // Each phase carries a third of the total: nothing to say.
        emoncms.feeds(i1 = 10.0, i2 = 10.0, i3 = 10.0)
        monitor.sweep()
        assertEquals(emptySet(), openPhaseAlarms(keyId))

        // 14 A, 10 A and 6 A: I1 and I3 are each 40 % off their third, past both windows.
        emoncms.feeds(i1 = 14.0, i2 = 10.0, i3 = 6.0)
        monitor.sweep()
        assertEquals(
            setOf(
                "I1:PHASE_IMBALANCE",
                "I1:PHASE_IMBALANCE_CRITICAL",
                "I3:PHASE_IMBALANCE",
                "I3:PHASE_IMBALANCE_CRITICAL"
            ),
            openPhaseAlarms(keyId)
        )
        val i1Critical = openAlarm(keyId, "I1", AlarmKind.PHASE_IMBALANCE_CRITICAL)
        assertEquals(40.0, i1Critical.value, 1e-6)
        assertEquals(30.0, i1Critical.threshold)
        assertEquals(10.0, openAlarm(keyId, "I1", AlarmKind.PHASE_IMBALANCE).threshold)

        // Back to a third each: all four clear, and the history keeps them.
        emoncms.feeds(i1 = 10.0, i2 = 10.0, i3 = 10.0)
        monitor.sweep()
        assertEquals(emptySet(), openPhaseAlarms(keyId))
        assertEquals(4, clearedPhaseAlarms(keyId))

        // 11.5 A, 10 A and 8.5 A: I1 and I3 are 15 % off. Past the warning window, short of critical.
        emoncms.feeds(i1 = 11.5, i2 = 10.0, i3 = 8.5)
        monitor.sweep()
        assertEquals(setOf("I1:PHASE_IMBALANCE", "I3:PHASE_IMBALANCE"), openPhaseAlarms(keyId))

        // I3's reading is two hours old. With one phase unjudgeable there is no balance to judge,
        // so the two open warnings stay exactly as they are - nothing clears, nothing opens.
        emoncms.feeds(i1 = 11.5, i2 = 10.0, i3 = 8.5, staleI3 = true)
        monitor.sweep()
        assertEquals(setOf("I1:PHASE_IMBALANCE", "I3:PHASE_IMBALANCE"), openPhaseAlarms(keyId))

        // The administrator switches both windows off. What they raised is closed rather than left
        // open for ever, even though the feed still shows the imbalance.
        thresholds.save(
            AlarmThreshold(
                accessKeyId = keyId,
                maxPower = 142_000.0,
                minVoltage = 230.0,
                phaseWarningWindow = null,
                phaseCriticalWindow = null
            )
        )
        emoncms.feeds(i1 = 11.5, i2 = 10.0, i3 = 8.5)
        monitor.sweep()
        assertEquals(emptySet(), openPhaseAlarms(keyId))

        // Power and voltage were healthy throughout, so the phase work raised nothing else.
        assertEquals(0, alarmsFor(keyId).count { it.phase.isEmpty() })
    }

    @Test
    fun `switching a kind off closes what it had open, and switching it on judges it again`() {
        val keyId = createAccessKey(uniqueResource(), uniqueKey())

        emoncms.feeds(i1 = 14.0, i2 = 10.0, i3 = 6.0)
        monitor.sweep()
        assertEquals(
            setOf(
                "I1:PHASE_IMBALANCE",
                "I1:PHASE_IMBALANCE_CRITICAL",
                "I3:PHASE_IMBALANCE",
                "I3:PHASE_IMBALANCE_CRITICAL"
            ),
            openPhaseAlarms(keyId)
        )

        // The warning kind goes off: its open alarms close, and the critical one stays open.
        setSwitches(keyId, """{"phaseWarningEnabled":false}""")
        monitor.sweep()
        assertEquals(
            setOf("I1:PHASE_IMBALANCE_CRITICAL", "I3:PHASE_IMBALANCE_CRITICAL"),
            openPhaseAlarms(keyId)
        )

        // Still imbalanced and still switched off: a later sweep does not bring it back.
        monitor.sweep()
        assertEquals(
            setOf("I1:PHASE_IMBALANCE_CRITICAL", "I3:PHASE_IMBALANCE_CRITICAL"),
            openPhaseAlarms(keyId)
        )

        // Switched back on: the warning is judged again and raised on the next sweep.
        setSwitches(keyId, """{"phaseWarningEnabled":true}""")
        monitor.sweep()
        assertEquals(
            setOf(
                "I1:PHASE_IMBALANCE",
                "I1:PHASE_IMBALANCE_CRITICAL",
                "I3:PHASE_IMBALANCE",
                "I3:PHASE_IMBALANCE_CRITICAL"
            ),
            openPhaseAlarms(keyId)
        )
    }

    @Test
    fun `switching the site's alarms off closes every kind, and on judges them again`() {
        val keyId = createAccessKey(uniqueResource(), uniqueKey())

        emoncms.feeds(i1 = 14.0, i2 = 10.0, i3 = 6.0)
        monitor.sweep()
        assertEquals(
            setOf(
                "I1:PHASE_IMBALANCE",
                "I1:PHASE_IMBALANCE_CRITICAL",
                "I3:PHASE_IMBALANCE",
                "I3:PHASE_IMBALANCE_CRITICAL"
            ),
            openPhaseAlarms(keyId)
        )

        // The whole site goes off: everything it had open closes.
        setSwitches(keyId, """{"alarmsEnabled":false}""")
        monitor.sweep()
        assertEquals(emptySet<String>(), openPhaseAlarms(keyId))

        // Still imbalanced, but nothing at the site is judged while it is off.
        monitor.sweep()
        assertEquals(emptySet<String>(), openPhaseAlarms(keyId))

        // Back on: every kind is judged again, and the phase alarms come back.
        setSwitches(keyId, """{"alarmsEnabled":true}""")
        monitor.sweep()
        assertEquals(
            setOf(
                "I1:PHASE_IMBALANCE",
                "I1:PHASE_IMBALANCE_CRITICAL",
                "I3:PHASE_IMBALANCE",
                "I3:PHASE_IMBALANCE_CRITICAL"
            ),
            openPhaseAlarms(keyId)
        )
    }

    /** The administrator's switch, through the same endpoint the app uses. */
    private fun setSwitches(keyId: Long, body: String) {
        mockMvc.perform(
            put("/api/admin/alarms/switches/$keyId")
                .header(HttpHeaders.AUTHORIZATION, "Bearer ${adminLogin().accessToken}")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
        ).andExpect(status().isOk)
    }

    private fun alarmsFor(keyId: Long): List<Alarm> =
        alarms.findAll().filter { it.accessKeyId == keyId }

    /** The open phase alarms of one site, as "phase:kind". */
    private fun openPhaseAlarms(keyId: Long): Set<String> =
        alarmsFor(keyId)
            .filter { it.isActive && it.phase.isNotEmpty() }
            .map { "${it.phase}:${it.kind.name}" }
            .toSet()

    private fun clearedPhaseAlarms(keyId: Long): Int =
        alarmsFor(keyId).count { !it.isActive && it.phase.isNotEmpty() }

    private fun openAlarm(keyId: Long, phase: String, kind: AlarmKind): Alarm =
        alarmsFor(keyId).single { it.isActive && it.phase == phase && it.kind == kind }

    private fun uniqueResource(): String =
        "phase-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun uniqueKey(): String =
        UUID.randomUUID().toString().replace("-", "")

    companion object {
        /** Serves the feed list the monitor reads, with whatever values the test last set. */
        private val emoncms = FakeEmoncms()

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
 * A stand-in for Emoncms's feed list, served on a loopback port for the life of the test class.
 *
 * The default answer is a balanced, healthy site, so a sweep of the other sites in the shared
 * database finds nothing to alarm about.
 */
internal class FakeEmoncms {

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    @Volatile
    private var body: String = feedList(10.0, 10.0, 10.0, staleI3 = false)

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/feed/list.json") { exchange ->
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    /** What the next sweep reads. [staleI3] gives I3 a timestamp two hours old. */
    fun feeds(i1: Double, i2: Double, i3: Double, staleI3: Boolean = false) {
        body = feedList(i1, i2, i3, staleI3)
    }

    fun stop() {
        server.stop(0)
    }
}

/** The feed list as Emoncms returns it: power and voltage healthy, the three phase currents as given. */
internal fun feedList(i1: Double, i2: Double, i3: Double, staleI3: Boolean): String {
    val now = Instant.now().epochSecond
    val twoHoursAgo = Instant.now().minus(Duration.ofHours(2)).epochSecond

    fun feed(name: String, value: Double, time: Long) =
        """{"id":"1","name":"$name","value":"$value","time":$time}"""

    return listOf(
        feed("PT", 3000.0, now),
        feed("VS", 230.0, now),
        feed("I1", i1, now),
        feed("I2", i2, now),
        feed("I3", i3, if (staleI3) twoHoursAgo else now),
    ).joinToString(prefix = "[", postfix = "]")
}
