package ma.electricwave

import ma.electricwave.service.PhaseBalance
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The arithmetic behind phase-balance alarms: how far each phase strays from its share, and
 * when a comparison is not worth making at all.
 */
class PhaseBalanceTest {

    private val now: Instant = Instant.ofEpochSecond(1_800_000_000)
    private val staleAfter: Duration = Duration.ofMinutes(15)

    private fun feed(name: String, amps: Double, age: Duration = Duration.ZERO): Map<String, Any?> = mapOf(
        "name" to name,
        "value" to amps,
        "time" to now.minus(age).epochSecond
    )

    // --- Deviation ----------------------------------------------------------------------

    @Test
    fun `an even load has no deviation`() {
        val deviations = PhaseBalance.deviations(mapOf("I1" to 10.0, "I2" to 10.0, "I3" to 10.0))
        assertEquals(mapOf("I1" to 0.0, "I2" to 0.0, "I3" to 0.0), deviations)
    }

    @Test
    fun `a phase carrying a fifth more than its share is twenty percent out`() {
        // 30 A in total, so each phase's share is 10 A. I1 carries 12 A and I3 carries 8 A.
        val deviations = PhaseBalance.deviations(mapOf("I1" to 12.0, "I2" to 10.0, "I3" to 8.0))!!
        assertEquals(20.0, deviations.getValue("I1"), 1e-9)
        assertEquals(0.0, deviations.getValue("I2"), 1e-9)
        assertEquals(20.0, deviations.getValue("I3"), 1e-9)
    }

    @Test
    fun `the same imbalance reads the same at any load`() {
        // Six amps and three hundred amps, both twenty percent out. The window is a percentage,
        // so the load must not change the answer.
        val light = PhaseBalance.deviations(mapOf("I1" to 2.4, "I2" to 2.0, "I3" to 1.6))!!
        val heavy = PhaseBalance.deviations(mapOf("I1" to 120.0, "I2" to 100.0, "I3" to 80.0))!!
        assertEquals(20.0, light.getValue("I1"), 1e-6)
        assertEquals(20.0, heavy.getValue("I1"), 1e-9)
    }

    @Test
    fun `negative currents are compared by their size`() {
        // A phase wired the wrong way round reads negative. It is no less loaded for that.
        val deviations = PhaseBalance.deviations(mapOf("I1" to -12.0, "I2" to 10.0, "I3" to 8.0))!!
        assertEquals(20.0, deviations.getValue("I1"), 1e-9)
    }

    @Test
    fun `a load too small to judge is not compared`() {
        // Four amps in total. A few tenths of an amp of meter error is a large share of that.
        assertNull(PhaseBalance.deviations(mapOf("I1" to 2.0, "I2" to 1.0, "I3" to 1.0)))
    }

    @Test
    fun `nothing to compare gives no deviations`() {
        assertNull(PhaseBalance.deviations(emptyMap()))
    }

    // --- Reading the feeds --------------------------------------------------------------

    @Test
    fun `reads the three phase currents when all are fresh`() {
        val feeds = listOf(feed("I1", 10.0), feed("I2", 11.0), feed("I3", 9.5), feed("PT", 300.0))
        assertEquals(
            mapOf("I1" to 10.0, "I2" to 11.0, "I3" to 9.5),
            PhaseBalance.currentsFrom(feeds, now, staleAfter)
        )
    }

    @Test
    fun `feed names match without regard to case`() {
        val feeds = listOf(feed("i1", 10.0), feed("i2", 10.0), feed("I3", 10.0))
        assertEquals(3, PhaseBalance.currentsFrom(feeds, now, staleAfter)?.size)
    }

    @Test
    fun `one missing phase means no balance can be judged`() {
        val feeds = listOf(feed("I1", 10.0), feed("I2", 11.0))
        assertNull(PhaseBalance.currentsFrom(feeds, now, staleAfter))
    }

    @Test
    fun `one stale phase means no balance can be judged`() {
        val feeds = listOf(
            feed("I1", 10.0),
            feed("I2", 11.0),
            feed("I3", 9.5, age = Duration.ofHours(2))
        )
        assertNull(PhaseBalance.currentsFrom(feeds, now, staleAfter))
    }
}
