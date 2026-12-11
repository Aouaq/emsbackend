package ma.electricwave.dto

import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.PositiveOrZero
import java.time.Instant

data class AlarmResponse(
    val id: Long,
    val resource: String,
    val kind: String,
    val severity: String,
    /** The phase a phase-balance alarm is about ("I1", "I2", "I3"); empty for every other kind. */
    val phase: String,
    val raisedAt: Instant,
    val clearedAt: Instant?,
    val value: Double,
    val threshold: Double
) {
    val active: Boolean get() = clearedAt == null
}

data class AlarmThresholdResponse(
    val resource: String,
    val maxPower: Double?,
    val minVoltage: Double?,

    /** Past this, a phase is out of balance, in percent of an even share. Null disables it. */
    val phaseWarningWindow: Double?,

    /** Past this, a phase is far out of balance, in percent of an even share. Null disables it. */
    val phaseCriticalWindow: Double?,

    /** Past this many minutes without data, the site is offline. Null disables it. */
    val offlineAfter: Double?,

    /** Whether anything at this site is judged. Off overrides the kinds below, which keep their own settings. */
    val alarmsEnabled: Boolean,

    /** Whether each kind is judged at all. Off means not judged, and its limit is kept. */
    val overPowerEnabled: Boolean,
    val underVoltageEnabled: Boolean,
    val phaseWarningEnabled: Boolean,
    val phaseCriticalEnabled: Boolean,
    val offlineEnabled: Boolean,

    /** True when no row exists and the application defaults are in force. */
    val usingDefaults: Boolean
)

/**
 * Null disables a check, which is deliberately different from zero: a ceiling of zero
 * watts is a limit every live site breaches permanently, so the two cannot share a
 * representation.
 */
data class AlarmThresholdRequest(
    @field:PositiveOrZero(message = "maxPower must not be negative")
    val maxPower: Double? = null,

    @field:PositiveOrZero(message = "minVoltage must not be negative")
    val minVoltage: Double? = null
)

/**
 * One site's phase-balance windows, in percent of an even share of the total. Null disables
 * that level, as it does for the power and voltage limits.
 *
 * Sent on its own rather than with [AlarmThresholdRequest]: that request replaces every limit
 * at once, so a client that predates the phase windows would silently switch them off. The
 * critical window may not be tighter than the warning window; the service checks that, since
 * it needs both values at once.
 */
data class AlarmPhaseWindowRequest(
    @field:PositiveOrZero(message = "phaseWarningWindow must not be negative")
    val phaseWarningWindow: Double? = null,

    @field:PositiveOrZero(message = "phaseCriticalWindow must not be negative")
    val phaseCriticalWindow: Double? = null
)

/**
 * One site's offline limit, in minutes since its newest reading. Null disables the check.
 *
 * Sent on its own, like [AlarmPhaseWindowRequest], so a client that predates this limit cannot
 * switch it off by omission.
 */
data class AlarmOfflineLimitRequest(
    @field:Positive(message = "offlineAfter must be positive")
    val offlineAfter: Double? = null
)

/**
 * Turns alarm kinds on or off for one site. A field left out is left as it is, so each request
 * changes only what it names. A kind that is off is not judged, and its limit is kept.
 */
data class AlarmSwitchRequest(
    val alarmsEnabled: Boolean? = null,
    val overPowerEnabled: Boolean? = null,
    val underVoltageEnabled: Boolean? = null,
    val phaseWarningEnabled: Boolean? = null,
    val phaseCriticalEnabled: Boolean? = null,
    val offlineEnabled: Boolean? = null
)

/**
 * The alarm list, plus when the server last managed to look.
 *
 * [lastSweepAt] is the difference between "nothing is wrong" and "nothing is watching".
 * An empty list means the same thing in both cases, and without this a stopped poller is
 * indistinguishable from a quiet fleet - which is the failure mode most likely to go
 * unnoticed, because it looks like good news.
 */
data class AlarmFeedResponse(
    val alarms: List<AlarmResponse>,
    val lastSweepAt: Instant?,
    val monitoringEnabled: Boolean
)
