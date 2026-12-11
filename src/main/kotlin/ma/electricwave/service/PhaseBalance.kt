package ma.electricwave.service

import java.time.Duration
import java.time.Instant
import kotlin.math.abs

/**
 * Phase balance: whether the three phase currents carry an even share of the load.
 *
 * A three-phase installation is in balance when each phase carries a third of the total.
 * A phase's deviation is how far its current strays from that third, as a percentage of the
 * third. So 10 means the phase carries a tenth more or less than its share, whatever the load,
 * which is why the windows are percentages and not amps.
 *
 * This object holds only the arithmetic. Reading the feeds and raising alarms stay with the
 * monitor, and the windows are per site, held on [ma.electricwave.domain.AlarmThreshold].
 */
object PhaseBalance {

    /** The Emoncms feeds that carry each phase's current, in amps. */
    val FEEDS: List<String> = listOf("I1", "I2", "I3")

    /**
     * The smallest total, in amps, worth comparing.
     *
     * Below it the ratio means nothing: a tenth of an amp of meter error is tens of percent
     * on a few amps, so an idle site would alarm on its own noise. Such a site holds, rather
     * than being judged.
     */
    const val MIN_TOTAL_AMPS = 5.0

    /**
     * How far each phase strays from its even share, in percent of that share, or null when
     * no comparison can be made.
     *
     * Magnitudes are compared. A phase wired the wrong way round reads negative without being
     * any less loaded, and the equilibrage screen shows magnitudes too.
     */
    fun deviations(
        currents: Map<String, Double>,
        minTotal: Double = MIN_TOTAL_AMPS
    ): Map<String, Double>? {
        if (currents.isEmpty()) return null
        val magnitudes = currents.mapValues { (_, amps) -> abs(amps) }
        val total = magnitudes.values.sum()
        if (total < minTotal) return null

        val share = total / magnitudes.size
        return magnitudes.mapValues { (_, amps) -> abs(amps - share) / share * 100.0 }
    }

    /**
     * The three phase currents from a feed list, or null unless every phase is present and fresh.
     *
     * One phase of three cannot be compared on its own, so a missing or stale phase makes the
     * balance unknowable for the whole site. A single-phase installation that does not publish
     * I2 and I3 never reaches the comparison.
     */
    fun currentsFrom(
        feeds: List<Map<String, Any?>>,
        now: Instant,
        staleAfter: Duration
    ): Map<String, Double>? {
        val currents = LinkedHashMap<String, Double>()
        for (name in FEEDS) {
            val (amps, time) = pickFeed(feeds, listOf(name)) ?: return null
            if (Duration.between(Instant.ofEpochSecond(time), now) > staleAfter) return null
            currents[name] = amps
        }
        return currents
    }
}
