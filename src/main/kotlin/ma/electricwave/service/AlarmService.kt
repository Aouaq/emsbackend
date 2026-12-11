package ma.electricwave.service

import ma.electricwave.domain.Alarm
import ma.electricwave.domain.AlarmKind
import ma.electricwave.domain.AlarmThreshold
import ma.electricwave.dto.AlarmFeedResponse
import ma.electricwave.dto.AlarmResponse
import ma.electricwave.dto.AlarmSwitchRequest
import ma.electricwave.dto.AlarmThresholdRequest
import ma.electricwave.dto.AlarmThresholdResponse
import ma.electricwave.exception.ApiException
import ma.electricwave.repository.AccessKeyRepository
import ma.electricwave.repository.AlarmRepository
import ma.electricwave.repository.AlarmThresholdRepository
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

@Service
class AlarmService(
    private val alarms: AlarmRepository,
    private val thresholds: AlarmThresholdRepository,
    private val accessKeys: AccessKeyRepository,
    /**
     * Optional: the monitor is absent when `app.monitor.enabled=false`, which is how the
     * test suite and any non-watching deployment run. The feed still answers in that
     * case - it just reports that nothing is watching, which is the honest answer.
     */
    private val monitor: ObjectProvider<SiteMonitorService>,
    @Value("\${app.monitor.default-max-power:142000}") private val defaultMaxPower: Double,
    @Value("\${app.monitor.default-min-voltage:230}") private val defaultMinVoltage: Double,
    @Value("\${app.monitor.default-phase-warning:10}") private val defaultPhaseWarning: Double,
    @Value("\${app.monitor.default-phase-critical:30}") private val defaultPhaseCritical: Double,
    @Value("\${app.monitor.default-offline-after:10}") private val defaultOfflineAfter: Double,
    private val auditService: AuditService
) {

    /** Alarms for the sites this user has claimed, newest first. */
    fun feed(userId: Long, limit: Int = 200): AlarmFeedResponse {
        val rows = alarms.findForUser(userId, limit.coerceIn(1, 500))
        val resources = resourceNames(rows)
        val watcher = monitor.getIfAvailable()

        return AlarmFeedResponse(
            alarms = rows.map { it.toResponse(resources[it.accessKeyId] ?: "") },
            lastSweepAt = watcher?.lastSweepAt,
            monitoringEnabled = watcher != null
        )
    }

    fun thresholdsFor(userId: Long): List<AlarmThresholdResponse> =
        accessKeys.findLinkedByUserId(userId).map { link ->
            val stored = thresholds.findById(link.getAccessKeyId()).orElse(null)
            AlarmThresholdResponse(
                resource = link.getResource(),
                // A stored null disables that check; only a missing row uses the defaults.
                maxPower = if (stored == null) defaultMaxPower else stored.maxPower,
                minVoltage = if (stored == null) defaultMinVoltage else stored.minVoltage,
                phaseWarningWindow = if (stored == null) defaultPhaseWarning else stored.phaseWarningWindow,
                phaseCriticalWindow = if (stored == null) defaultPhaseCritical else stored.phaseCriticalWindow,
                offlineAfter = if (stored == null) defaultOfflineAfter else stored.offlineAfter,
                alarmsEnabled = stored?.alarmsEnabled ?: true,
                overPowerEnabled = stored?.overPowerEnabled ?: true,
                underVoltageEnabled = stored?.underVoltageEnabled ?: true,
                phaseWarningEnabled = stored?.phaseWarningEnabled ?: true,
                phaseCriticalEnabled = stored?.phaseCriticalEnabled ?: true,
                offlineEnabled = stored?.offlineEnabled ?: true,
                usingDefaults = stored == null
            )
        }

    @Transactional
    fun setThresholds(
        userId: Long,
        resource: String,
        request: AlarmThresholdRequest
    ): AlarmThresholdResponse {
        // Only sites the caller has claimed. Resolved from their own links rather than
        // by looking the resource up globally, so an unlinked resource is simply not
        // found - the response cannot be used to discover which sites exist.
        val link = accessKeys.findLinkedByUserId(userId)
            .firstOrNull { it.getResource().equals(resource, ignoreCase = true) }
            ?: throw ApiException(HttpStatus.NOT_FOUND, "No such account", "NOT_FOUND")

        val row = thresholds.findById(link.getAccessKeyId())
            .orElseGet { newRow(link.getAccessKeyId()) }
            .apply {
                maxPower = request.maxPower
                minVoltage = request.minVoltage
                updatedAt = Instant.now()
            }
        thresholds.save(row)

        return AlarmThresholdResponse(
            resource = link.getResource(),
            maxPower = row.maxPower,
            minVoltage = row.minVoltage,
            phaseWarningWindow = row.phaseWarningWindow,
            phaseCriticalWindow = row.phaseCriticalWindow,
            offlineAfter = row.offlineAfter,
            overPowerEnabled = row.overPowerEnabled,
            underVoltageEnabled = row.underVoltageEnabled,
            phaseWarningEnabled = row.phaseWarningEnabled,
            phaseCriticalEnabled = row.phaseCriticalEnabled,
            offlineEnabled = row.offlineEnabled,
            alarmsEnabled = row.alarmsEnabled,
            usingDefaults = false
        )
    }

    /**
     * Turns alarm kinds on or off for one site the caller has claimed.
     *
     * Only the fields the request names change. A kind that is off is not judged, and the limit
     * behind it is kept, so switching it back on restores that limit. Audited, because a client
     * switching an alarm off is the kind of change someone will later need to explain.
     */
    @Transactional
    fun setSwitches(userId: Long, resource: String, request: AlarmSwitchRequest): AlarmThresholdResponse {
        // The same link check as the limits: a site the caller has not claimed is simply not found.
        val link = accessKeys.findLinkedByUserId(userId)
            .firstOrNull { it.getResource().equals(resource, ignoreCase = true) }
            ?: throw ApiException(HttpStatus.NOT_FOUND, "No such account", "NOT_FOUND")

        val row = thresholds.findById(link.getAccessKeyId())
            .orElseGet { newRow(link.getAccessKeyId()) }
            .apply {
                applySwitches(request)
                updatedAt = Instant.now()
            }
        thresholds.save(row)

        auditService.record(
            "ALARM_SWITCHES_UPDATED",
            actorUserId = userId,
            resource = link.getResource(),
            details = request.changes()
        )
        return AlarmThresholdResponse(
            resource = link.getResource(),
            maxPower = row.maxPower,
            minVoltage = row.minVoltage,
            phaseWarningWindow = row.phaseWarningWindow,
            phaseCriticalWindow = row.phaseCriticalWindow,
            offlineAfter = row.offlineAfter,
            overPowerEnabled = row.overPowerEnabled,
            underVoltageEnabled = row.underVoltageEnabled,
            phaseWarningEnabled = row.phaseWarningEnabled,
            phaseCriticalEnabled = row.phaseCriticalEnabled,
            offlineEnabled = row.offlineEnabled,
            alarmsEnabled = row.alarmsEnabled,
            usingDefaults = false
        )
    }

    /**
     * A row for a site that has none yet, holding the defaults for every limit.
     *
     * Every field is set, not only the one being changed: a null limit means "disabled", so a
     * row created with a limit left blank would switch that check off.
     */
    private fun newRow(accessKeyId: Long) = AlarmThreshold(
        accessKeyId = accessKeyId,
        maxPower = defaultMaxPower,
        minVoltage = defaultMinVoltage,
        phaseWarningWindow = defaultPhaseWarning,
        phaseCriticalWindow = defaultPhaseCritical,
        offlineAfter = defaultOfflineAfter
    )

    /** Access key id to resource name, in one query rather than one per alarm. */
    private fun resourceNames(rows: List<Alarm>): Map<Long, String> {
        if (rows.isEmpty()) return emptyMap()
        val ids = rows.map { it.accessKeyId }.toSet()
        return accessKeys.findAllById(ids).associate { it.id to it.resource }
    }

    private fun Alarm.toResponse(resource: String) = AlarmResponse(
        id = id,
        resource = resource,
        kind = kind.name,
        severity = severityOf(kind),
        phase = phase,
        raisedAt = raisedAt,
        clearedAt = clearedAt,
        value = value,
        threshold = threshold
    )

    companion object {
        /**
         * Over-power is a fault; under-voltage is a warning.
         *
         * Drawing more than an installation is rated for risks the installation, while a
         * sagging supply is usually the grid's doing and outside anyone's control here. A
         * phase far out of balance is a fault for the same reason as over-power: the
         * installation is being run outside what it is built for. A phase merely past its
         * warning window is a warning.
         *
         * A site that has stopped sending data is a fault: nothing at it is being watched.
         */
        fun severityOf(kind: AlarmKind): String =
            when (kind) {
                AlarmKind.OVER_POWER, AlarmKind.PHASE_IMBALANCE_CRITICAL, AlarmKind.OFFLINE -> "FAULT"
                AlarmKind.UNDER_VOLTAGE, AlarmKind.PHASE_IMBALANCE -> "WARNING"
            }
    }
}

/** Applies the switches a request names, and leaves every other switch as it is. */
internal fun AlarmThreshold.applySwitches(request: AlarmSwitchRequest) {
    request.overPowerEnabled?.let { overPowerEnabled = it }
    request.underVoltageEnabled?.let { underVoltageEnabled = it }
    request.phaseWarningEnabled?.let { phaseWarningEnabled = it }
    request.alarmsEnabled?.let { alarmsEnabled = it }
    request.phaseCriticalEnabled?.let { phaseCriticalEnabled = it }
    request.offlineEnabled?.let { offlineEnabled = it }
}

/** The switches a request actually changes, for the audit trail. */
internal fun AlarmSwitchRequest.changes(): Map<String, Any> = buildMap {
    overPowerEnabled?.let { put("overPowerEnabled", it) }
    underVoltageEnabled?.let { put("underVoltageEnabled", it) }
    phaseWarningEnabled?.let { put("phaseWarningEnabled", it) }
    alarmsEnabled?.let { put("alarmsEnabled", it) }
    phaseCriticalEnabled?.let { put("phaseCriticalEnabled", it) }
    offlineEnabled?.let { put("offlineEnabled", it) }
}
