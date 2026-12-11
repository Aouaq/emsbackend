package ma.electricwave.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * The limits one site is judged against.
 *
 * Every limit is nullable and a null disables that check, which is not the same as zero: a
 * ceiling of zero watts is a limit every live site breaches permanently. A site with no row
 * at all uses the application defaults, so a newly registered installation is watched from
 * the moment it exists.
 */
@Entity
@Table(name = "alarm_thresholds")
class AlarmThreshold(
    @Id
    @Column(name = "access_key_id")
    var accessKeyId: Long = 0,

    /** Alarm when total power rises above this, in watts. */
    @Column(name = "max_power")
    var maxPower: Double? = null,

    /** Alarm when voltage falls below this, in volts. */
    @Column(name = "min_voltage")
    var minVoltage: Double? = null,

    /**
     * Alarm when one phase strays further than this from its even share of the total, in
     * percent of that share. Null disables the check.
     */
    @Column(name = "phase_warning_window")
    var phaseWarningWindow: Double? = 10.0,

    /** As [phaseWarningWindow], for the critical alarm. Null disables it. */
    @Column(name = "phase_critical_window")
    var phaseCriticalWindow: Double? = 30.0,

    /**
     * Alarm when the site has sent no data for longer than this, in minutes. Null disables the
     * check.
     */
    @Column(name = "offline_after")
    var offlineAfter: Double? = 10.0,

    /**
     * Whether each kind is judged at all for this site. Off stops it being judged and closes what
     * it had open, but the limit stays, so switching it back on restores that limit.
     */
    @Column(name = "over_power_enabled", nullable = false)
    var overPowerEnabled: Boolean = true,

    @Column(name = "under_voltage_enabled", nullable = false)
    var underVoltageEnabled: Boolean = true,

    @Column(name = "phase_warning_enabled", nullable = false)
    var phaseWarningEnabled: Boolean = true,

    @Column(name = "phase_critical_enabled", nullable = false)
    var phaseCriticalEnabled: Boolean = true,

    @Column(name = "offline_enabled", nullable = false)
    var offlineEnabled: Boolean = true,

    /**
     * Whether anything at this site is judged. Off overrides every kind above, and each kind keeps
     * its own setting, so switching the site back on restores exactly what was on before.
     */
    @Column(name = "alarms_enabled", nullable = false)
    var alarmsEnabled: Boolean = true,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.now()
)
