package ma.electricwave

import ma.electricwave.domain.AlarmKind
import ma.electricwave.service.AlarmDecision
import ma.electricwave.service.AlarmLogic
import ma.electricwave.service.AlarmService
import ma.electricwave.service.offlineMinutes
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals

/**
 * The offline decision on its own: minutes without data against the site's offline limit, judged
 * with the same [AlarmLogic.decide] latch as every other kind.
 */
class OfflineAlarmLogicTest {

    private val deadband = 0.01
    private val offlineAfter = 10.0

    private fun decide(minutes: Double, isOpen: Boolean) =
        AlarmLogic.decide(AlarmKind.OFFLINE, minutes, offlineAfter, deadband, isOpen)

    @Test
    fun `within the limit raises nothing`() {
        assertEquals(AlarmDecision.HOLD, decide(0.5, isOpen = false))
        assertEquals(AlarmDecision.HOLD, decide(9.9, isOpen = false))
        // Exactly on the limit is not past it.
        assertEquals(AlarmDecision.HOLD, decide(10.0, isOpen = false))
    }

    @Test
    fun `past the limit raises the alarm`() {
        assertEquals(AlarmDecision.RAISE, decide(10.5, isOpen = false))
        assertEquals(AlarmDecision.RAISE, decide(600.0, isOpen = false))
    }

    @Test
    fun `repeated sweeps while still offline raise nothing again`() {
        assertEquals(AlarmDecision.HOLD, decide(12.0, isOpen = true))
        assertEquals(AlarmDecision.HOLD, decide(600.0, isOpen = true))
    }

    @Test
    fun `data coming back clears it`() {
        assertEquals(AlarmDecision.CLEAR, decide(0.2, isOpen = true))
    }

    @Test
    fun `a disabled limit closes what it had open and raises nothing`() {
        assertEquals(AlarmDecision.CLEAR, AlarmLogic.decide(AlarmKind.OFFLINE, 30.0, null, deadband, true))
        assertEquals(AlarmDecision.HOLD, AlarmLogic.decide(AlarmKind.OFFLINE, 30.0, null, deadband, false))
    }

    @Test
    fun `offline is a fault`() {
        assertEquals("FAULT", AlarmService.severityOf(AlarmKind.OFFLINE))
    }

    @Test
    fun `minutes offline are measured from the newest reading and never negative`() {
        val now = Instant.parse("2026-12-11T10:00:00Z")
        assertEquals(7.5, offlineMinutes(now.minusSeconds(450).epochSecond, now), 1e-9)
        assertEquals(0.0, offlineMinutes(now.epochSecond, now), 1e-9)
        // A site clock running ahead of ours has just sent data.
        assertEquals(0.0, offlineMinutes(now.plusSeconds(120).epochSecond, now), 1e-9)
    }
}
