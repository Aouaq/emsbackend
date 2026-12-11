package ma.electricwave.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/** What tripped. */
enum class AlarmKind {
    /** Total power above the site's ceiling. */
    OVER_POWER,

    /** Voltage below the site's floor. */
    UNDER_VOLTAGE,

    /**
     * One phase carries more than its share of the total, beyond the warning window.
     * Raised per phase - see [Alarm.phase].
     */
    PHASE_IMBALANCE,

    /**
     * One phase is far off its share, beyond the critical window. Raised per phase, and
     * independently of [PHASE_IMBALANCE]: a phase past the critical window is past the warning
     * window too, so both can be open at once.
     */
    PHASE_IMBALANCE_CRITICAL,

    /**
     * The site has sent no data for longer than its offline limit (10 minutes by default).
     * Raised once per outage and cleared when data returns. [Alarm.value] and [Alarm.threshold]
     * are in minutes.
     */
    OFFLINE
}

/**
 * One crossing: raised when a reading passed a limit, cleared when it came back.
 *
 * `clearedAt == null` means the alarm is open, and a partial unique index on
 * `(access_key_id, kind, phase) where cleared_at is null` makes "at most one open alarm per
 * site, kind and phase" a database rule rather than a convention the poller has to maintain.
 */
@Entity
@Table(name = "alarms")
class Alarm(
    @Column(name = "access_key_id", nullable = false)
    var accessKeyId: Long = 0,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    var kind: AlarmKind = AlarmKind.OVER_POWER,

    @Column(name = "raised_at", nullable = false)
    var raisedAt: Instant = Instant.now(),

    @Column(name = "cleared_at")
    var clearedAt: Instant? = null,

    /**
     * The reading that tripped it and the limit it crossed, both stored.
     *
     * The threshold is copied rather than referenced because limits get edited: an entry
     * holding only the reading stops explaining itself the moment someone retunes the
     * site, and the history is most useful precisely when you are deciding whether the
     * old limit was right.
     */
    @Column(nullable = false)
    var value: Double = 0.0,

    @Column(nullable = false)
    var threshold: Double = 0.0,

    /**
     * Which phase a phase-balance alarm is about - "I1", "I2" or "I3" - and empty for every
     * other kind.
     *
     * Empty rather than null because the open-alarm index counts two NULLs as different rows,
     * so a nullable column would let one site hold the same alarm open twice.
     */
    @Column(nullable = false, length = 4)
    var phase: String = "",

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0
) {
    val isActive: Boolean get() = clearedAt == null
}
