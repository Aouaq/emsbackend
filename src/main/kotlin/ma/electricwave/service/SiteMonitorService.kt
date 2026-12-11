package ma.electricwave.service

import ma.electricwave.domain.AccessKey
import ma.electricwave.domain.Alarm
import ma.electricwave.domain.AlarmKind
import ma.electricwave.repository.AlarmRepository
import ma.electricwave.repository.AlarmThresholdRepository
import ma.electricwave.repository.AccessKeyRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClient
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Something crossed a limit, or came back. Published so the stream can stay ignorant of polling. */
data class AlarmChangedEvent(
    val alarm: Alarm,
    val resource: String,
    val raised: Boolean
)

/**
 * Watches every registered site and records crossings.
 *
 * This is the piece that makes monitoring independent of anyone looking. The app can only
 * evaluate while it is open, which is no use at three in the morning; here the check runs
 * on a timer against readings the server fetches itself.
 *
 * It is also the reason the backend reaches Emoncms again after the gateway was removed.
 * That removal was right - the gateway proxied reads the app could make for itself. This
 * is different in kind: a server cannot watch data it is not allowed to see.
 *
 * **Requires the instance to be awake.** On a host that sleeps when idle, a scheduled
 * sweep simply does not happen, and the symptom is an alarm list that stays empty and
 * looks like good news. Keep something pinging the health endpoint.
 */
@Service
@ConditionalOnProperty(
    name = ["app.monitor.enabled"],
    havingValue = "true",
    matchIfMissing = true
)
class SiteMonitorService(
    private val accessKeys: AccessKeyRepository,
    private val alarms: AlarmRepository,
    private val thresholds: AlarmThresholdRepository,
    private val crypto: CryptoService,
    private val events: ApplicationEventPublisher,
    @Value("\${app.monitor.emoncms-base-url}") private val emoncmsBaseUrl: String,
    @Value("\${app.monitor.default-max-power:142000}") private val defaultMaxPower: Double,
    @Value("\${app.monitor.default-min-voltage:230}") private val defaultMinVoltage: Double,
    @Value("\${app.monitor.stale-after:PT15M}") private val staleAfter: Duration,
    @Value("\${app.monitor.clear-deadband:0.01}") private val clearDeadband: Double,
    @Value("\${app.monitor.concurrency:4}") private val concurrency: Int,
    @Value("\${app.monitor.default-phase-warning:10}") private val defaultPhaseWarning: Double,
    @Value("\${app.monitor.default-phase-critical:30}") private val defaultPhaseCritical: Double,
    @Value("\${app.monitor.default-offline-after:10}") private val defaultOfflineAfter: Double
) {

    private val log = LoggerFactory.getLogger(SiteMonitorService::class.java)

    /**
     * The same client shape the mail transport uses: the JDK factory rather than
     * `SimpleClientHttpRequestFactory`, which wraps HttpURLConnection and discards the
     * response body on a 401 - exactly the failure a wrong Emoncms key produces.
     */
    private val client: RestClient = RestClient.builder()
        .baseUrl(emoncmsBaseUrl.trimEnd('/'))
        .requestFactory(
            JdkClientHttpRequestFactory(
                HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .version(HttpClient.Version.HTTP_1_1)
                    .build()
            ).apply { setReadTimeout(Duration.ofSeconds(15)) }
        )
        .build()

    /**
     * When the last sweep finished, so a client can tell "quiet" from "not running".
     *
     * A backing field rather than `private set`: the kotlin-spring plugin opens every
     * member of a `@Service`, and an open property may not have a private setter.
     */
    @Volatile
    private var lastSweep: Instant? = null

    val lastSweepAt: Instant? get() = lastSweep

    @Scheduled(fixedDelayString = "\${app.monitor.interval:PT30S}")
    fun sweep() {
        val sites = accessKeys.findAllByIsActiveTrueOrderByResource()
        if (sites.isEmpty()) {
            lastSweep = Instant.now()
            return
        }

        // Bounded concurrency. Twelve sequential round trips do not fit in a thirty
        // second tick, and an unbounded pool would open twelve sockets at once on a
        // free-tier instance that has little else to give.
        val pool = Executors.newFixedThreadPool(concurrency.coerceIn(1, 8))
        try {
            val work = sites.map { site -> Callable { checkSite(site) } }
            pool.invokeAll(work, 25, TimeUnit.SECONDS)
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            pool.shutdownNow()
        }
        lastSweep = Instant.now()
    }

    private fun checkSite(site: AccessKey) {
        val reading = try {
            read(site)
        } catch (ex: Exception) {
            // One unreachable site must not end the sweep for the other eleven.
            log.warn("Monitor: could not read {}: {}", site.resource, ex.message)
            return
        } ?: return

        // Only the absence of a row falls back to the defaults. A stored row with a null
        // limit is a check the administrator deliberately switched off, and treating that
        // as "use the default" would make the switch do nothing.
        val limits = thresholds.findById(site.id).orElse(null)
        val maxPower = if (limits == null) defaultMaxPower else limits.maxPower
        val minVoltage = if (limits == null) defaultMinVoltage else limits.minVoltage
        val phaseWarning = if (limits == null) defaultPhaseWarning else limits.phaseWarningWindow
        val phaseCritical = if (limits == null) defaultPhaseCritical else limits.phaseCriticalWindow
        val offlineAfter = if (limits == null) defaultOfflineAfter else limits.offlineAfter

        // A kind is judged only when the site's alarms are on and its own switch is on. Anything
        // not judged has what it has open closed, and nothing new opens. That holds even when the
        // phases cannot be read, so it does not wait on them.
        val siteOn = limits?.alarmsEnabled ?: true
        val overPowerOn = siteOn && (limits?.overPowerEnabled ?: true)
        val underVoltageOn = siteOn && (limits?.underVoltageEnabled ?: true)
        val phaseWarningOn = siteOn && (limits?.phaseWarningEnabled ?: true)
        val phaseCriticalOn = siteOn && (limits?.phaseCriticalEnabled ?: true)
        val offlineOn = siteOn && (limits?.offlineEnabled ?: true)

        // Offline is judged first, and on every reading the site returned at all, stale or not:
        // a site past stale-after is exactly the one this check is for. It latches like every
        // other kind: raised once per outage, cleared on the first sweep that sees fresh data.
        if (offlineOn) {
            evaluate(site, AlarmKind.OFFLINE, "", reading.offlineMinutes, offlineAfter, clearDeadband)
        } else {
            closeOpen(site, AlarmKind.OFFLINE)
        }

        // Readings too old to judge: the other kinds hold, as they always have. Alarms they had
        // open stay open, because a site that is not sending cannot show it has recovered.
        if (reading.stale) return

        if (overPowerOn) {
            evaluate(site, AlarmKind.OVER_POWER, "", reading.power, maxPower, clearDeadband)
        } else {
            closeOpen(site, AlarmKind.OVER_POWER)
        }
        if (underVoltageOn) {
            evaluate(site, AlarmKind.UNDER_VOLTAGE, "", reading.voltage, minVoltage, clearDeadband)
        } else {
            closeOpen(site, AlarmKind.UNDER_VOLTAGE)
        }
        if (phaseWarningOn) {
            evaluatePhases(site, reading.phases, AlarmKind.PHASE_IMBALANCE, phaseWarning)
        } else {
            closeOpen(site, AlarmKind.PHASE_IMBALANCE)
        }
        if (phaseCriticalOn) {
            evaluatePhases(site, reading.phases, AlarmKind.PHASE_IMBALANCE_CRITICAL, phaseCritical)
        } else {
            closeOpen(site, AlarmKind.PHASE_IMBALANCE_CRITICAL)
        }
    }

    /**
     * Raises and clears one check, per [AlarmLogic.decide].
     *
     * The decision lives in [AlarmLogic] because it is the part worth testing, and testing it
     * through this method would mean standing up a database, an Emoncms and a clock to assert
     * a comparison. This method only carries the decision out.
     */
    private fun evaluate(
        site: AccessKey,
        kind: AlarmKind,
        phase: String,
        value: Double?,
        threshold: Double?,
        deadband: Double
    ) {
        val open = alarms.findFirstByAccessKeyIdAndKindAndPhaseAndClearedAtIsNull(site.id, kind, phase)
        when (AlarmLogic.decide(kind, value, threshold, deadband, isOpen = open.isPresent)) {
            AlarmDecision.HOLD -> Unit

            AlarmDecision.RAISE -> {
                // RAISE only comes back when both are present; the guards keep the types honest.
                val reading = value ?: return
                val limit = threshold ?: return
                val alarm = Alarm(
                    accessKeyId = site.id,
                    kind = kind,
                    phase = phase,
                    raisedAt = Instant.now(),
                    value = reading,
                    threshold = limit
                )
                try {
                    events.publishEvent(AlarmChangedEvent(alarms.save(alarm), site.resource, raised = true))
                    log.info("Alarm raised: {} {} {} {} (limit {})", site.resource, kind, phase, reading, limit)
                } catch (ex: DataIntegrityViolationException) {
                    // The partial unique index caught a race with an overlapping sweep.
                    // The other tick recorded it; nothing to do and nothing wrong.
                    log.debug("Monitor: {} {} {} already open", site.resource, kind, phase)
                }
            }

            AlarmDecision.CLEAR -> {
                val alarm = open.get().apply { clearedAt = Instant.now() }
                events.publishEvent(AlarmChangedEvent(alarms.save(alarm), site.resource, raised = false))
                log.info("Alarm cleared: {} {} {} {}", site.resource, kind, phase, value ?: "(check switched off)")
            }
        }
    }

    /**
     * Compares each phase with its even share, against one window.
     *
     * Each window raises its own alarm, so a phase past the critical window has an open
     * warning and an open critical at once. Nothing is judged when the phases cannot be read
     * or the load is too small to compare: those hold, like any reading that cannot be made.
     */
    private fun evaluatePhases(
        site: AccessKey,
        currents: Map<String, Double>?,
        kind: AlarmKind,
        window: Double?
    ) {
        val deviations = currents?.let { PhaseBalance.deviations(it) } ?: return
        for ((phase, deviation) in deviations) {
            evaluate(site, kind, phase, deviation, window, PHASE_CLEAR_DEADBAND)
        }
    }

    /**
     * Closes every open alarm of one kind on a site, for a kind that has been switched off.
     *
     * Goes through the same publish path as a normal clear, so the phone hears "back to normal"
     * the same way. A switched-off kind is not judged, so nothing else would ever close it.
     */
    private fun closeOpen(site: AccessKey, kind: AlarmKind) {
        for (alarm in alarms.findAllByAccessKeyIdAndKindAndClearedAtIsNull(site.id, kind)) {
            alarm.clearedAt = Instant.now()
            events.publishEvent(AlarmChangedEvent(alarms.save(alarm), site.resource, raised = false))
            log.info("Alarm closed, kind switched off: {} {} {}", site.resource, kind, alarm.phase)
        }
    }

    private data class Reading(
        val power: Double?,
        val voltage: Double?,
        /** Current per phase, in amps. Null unless every phase is present and fresh. */
        val phases: Map<String, Double>?,
        /** Minutes since the site's newest power or voltage reading. */
        val offlineMinutes: Double,
        /** True when that reading is older than stale-after, so only offline is judged. */
        val stale: Boolean
    )

    /**
     * Null when there is nothing to judge at all: no feed list, or neither a power nor a voltage
     * feed. A site whose data is merely old still returns a reading, marked [Reading.stale], so
     * that it can be judged offline.
     */
    private fun read(site: AccessKey): Reading? {
        val apiKey = crypto.decrypt(site.emoncmsApiKeyEnc)
        val feeds = client.get()
            .uri { it.path("/feed/list.json").queryParam("apikey", apiKey).build() }
            .retrieve()
            .body(object : org.springframework.core.ParameterizedTypeReference<List<Map<String, Any?>>>() {})
            ?: return null

        val power = pickFeed(feeds, POWER_NAMES)
        val voltage = pickFeed(feeds, VOLTAGE_NAMES)
        val newest = listOfNotNull(power?.second, voltage?.second).maxOrNull() ?: return null

        // A site that stopped reporting keeps returning whatever it last wrote. Judging
        // that would latch an alarm on a months-old number which can never clear, because
        // the site is not sending anything that could bring it back under the limit.
        val now = Instant.now()
        val age = Duration.between(Instant.ofEpochSecond(newest), now)
        val offlineMinutes = offlineMinutes(newest, now)
        if (age > staleAfter) {
            return Reading(null, null, null, offlineMinutes, stale = true)
        }

        return Reading(
            power = power?.first,
            voltage = voltage?.first,
            phases = PhaseBalance.currentsFrom(feeds, now, staleAfter),
            offlineMinutes = offlineMinutes,
            stale = false
        )
    }

    private companion object {
        /**
         * These sites do not share a feed vocabulary - some name their channels in
         * French - so matching one name would silently leave those sites unwatched.
         * Mirrors the list the app uses.
         */
        val POWER_NAMES = listOf("PT", "P_TOTALE", "PUISSANCE", "POWER")
        val VOLTAGE_NAMES = listOf("VS", "TENSION", "VOLTAGE", "V")

        /**
         * Phase deviation moves with the load, far more than voltage moves with the supply, so
         * the clear line sits a tenth of the window below the raise line instead of the 1 % used
         * for power and voltage. Without it a phase hovering at its window would alarm and
         * clear on alternate sweeps.
         */
        const val PHASE_CLEAR_DEADBAND = 0.10
    }
}

/**
 * The first feed matching any of [names], with its value and timestamp.
 *
 * Names are matched case-insensitively, in the order given. Shared by the power and voltage
 * reads and by the phase balance, so all three agree on what a feed is called.
 */
internal fun pickFeed(feeds: List<Map<String, Any?>>, names: List<String>): Pair<Double, Long>? {
    for (name in names) {
        for (feed in feeds) {
            if (feed["name"]?.toString()?.uppercase() != name) continue
            val value = feed["value"]?.toString()?.toDoubleOrNull() ?: continue
            val time = feed["time"]?.toString()?.toDoubleOrNull()?.toLong() ?: continue
            return value to time
        }
    }
    return null
}

/**
 * Minutes from [lastDataEpochSeconds] (the site's newest feed timestamp, as Emoncms reports it)
 * to [now]. Never negative: a site whose clock runs ahead of ours has just sent data.
 */
internal fun offlineMinutes(lastDataEpochSeconds: Long, now: Instant): Double =
    (Duration.between(Instant.ofEpochSecond(lastDataEpochSeconds), now).toMillis() / 60_000.0)
        .coerceAtLeast(0.0)
