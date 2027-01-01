package nl.vdzon.agentruntime.server.v2

import jakarta.servlet.http.HttpServletRequest
import nl.vdzon.agentruntime.contracts.v2.*
import nl.vdzon.agentruntime.server.config.ApiException
import nl.vdzon.agentruntime.server.config.RuntimeProperties
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

@RestController
class V2SubscriptionUsageController(private val service: V2SubscriptionUsageService) {
    @PostMapping("/v2/workers/{workerId}/subscription-usage")
    fun append(@PathVariable workerId: String, @RequestBody body: AppendSubscriptionUsageRequest, request: HttpServletRequest): ResponseEntity<Void> {
        request.requireWorker()
        service.append(workerId, body)
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/v2/management/usage/subscriptions")
    fun get(@RequestParam(defaultValue = "168") hours: Int, request: HttpServletRequest): SubscriptionUsageResponse {
        request.requireAdmin()
        return service.load(hours)
    }
}

internal data class StoredSubscriptionUsage(
    val value: SubscriptionUsageObservation,
    val planSource: SubscriptionPlanSource,
)

@Repository
class V2SubscriptionUsageStore(private val jdbc: JdbcTemplate) {
    /** Keeps the highest reading per minute, so replays and concurrent workers cannot add rows. */
    internal fun append(workerId: String, entry: StoredSubscriptionUsage) {
        val value = entry.value
        if (raise(workerId, entry) > 0) return
        try {
            jdbc.update(
                """INSERT INTO runtime_v2_subscription_usage
                    (vendor_id,account_key,plan_type,plan_source,limit_key,limit_type,limit_label,window_minutes,used_percent,resets_at,observed_at,observed_minute,source,worker_id,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                value.vendorId, value.accountKey, value.planType, entry.planSource.name, value.limitKey, value.limitType.name, value.limitLabel,
                value.windowMinutes, value.usedPercent.toBigDecimal(), value.resetsAt?.let(V2JobStore::utc), V2JobStore.utc(value.observedAt),
                minute(value.observedAt), value.source.name, workerId, V2JobStore.utc(Instant.now()),
            )
        } catch (_: DuplicateKeyException) {
            raise(workerId, entry)
        }
    }

    private fun raise(workerId: String, entry: StoredSubscriptionUsage): Int {
        val value = entry.value
        return jdbc.update(
            """UPDATE runtime_v2_subscription_usage SET used_percent=?,resets_at=?,observed_at=?,source=?,worker_id=?
                WHERE vendor_id=? AND account_key=? AND limit_key=? AND observed_minute=? AND used_percent<?""",
            value.usedPercent.toBigDecimal(), value.resetsAt?.let(V2JobStore::utc), V2JobStore.utc(value.observedAt), value.source.name, workerId,
            value.vendorId, value.accountKey, value.limitKey, minute(value.observedAt), value.usedPercent.toBigDecimal(),
        )
    }

    /** Everything since [from], plus the last older reading of limits that have gone quiet. */
    internal fun since(from: Instant): List<StoredSubscriptionUsage> = jdbc.query(
        """SELECT * FROM runtime_v2_subscription_usage u WHERE u.observed_at>=? OR u.id IN (
                SELECT MAX(l.id) FROM runtime_v2_subscription_usage l JOIN (
                    SELECT vendor_id,account_key,limit_key,MAX(observed_minute) AS last_minute
                    FROM runtime_v2_subscription_usage GROUP BY vendor_id,account_key,limit_key
                ) m ON m.vendor_id=l.vendor_id AND m.account_key=l.account_key AND m.limit_key=l.limit_key AND m.last_minute=l.observed_minute
                GROUP BY l.vendor_id,l.account_key,l.limit_key)
            ORDER BY u.vendor_id,u.account_key,u.limit_key,u.observed_at""",
        { rs, _ ->
            StoredSubscriptionUsage(
                SubscriptionUsageObservation(
                    rs.getString("vendor_id"), rs.getString("account_key"), rs.getString("limit_key"), SubscriptionLimitType.valueOf(rs.getString("limit_type")),
                    rs.getBigDecimal("used_percent").toDouble(), V2JobStore.instant(rs.getObject("observed_at")), SubscriptionUsageSource.valueOf(rs.getString("source")),
                    rs.getString("plan_type"), rs.getString("limit_label"), (rs.getObject("window_minutes") as? Number)?.toInt(),
                    rs.getObject("resets_at")?.let(V2JobStore::instant),
                ),
                SubscriptionPlanSource.valueOf(rs.getString("plan_source")),
            )
        },
        V2JobStore.utc(from),
    )

    private fun minute(at: Instant) = Math.floorDiv(at.epochSecond, 60)
}

@Service
class V2SubscriptionUsageService(
    private val store: V2SubscriptionUsageStore,
    private val workers: V2WorkerStore,
    private val properties: RuntimeProperties,
) {
    fun append(workerId: String, request: AppendSubscriptionUsageRequest) {
        if (workers.bootId(workerId) != request.bootId) throw ApiException("WORKER_BOOT_MISMATCH", "Worker must register this boot ID.", HttpStatus.CONFLICT)
        if (request.observations.size !in 1..MAX_OBSERVATIONS) throw invalid("Send between 1 and $MAX_OBSERVATIONS observations.")
        // Validate the whole batch first, so a rejected batch leaves nothing behind.
        val now = Instant.now()
        request.observations.forEach { validate(it, now) }
        request.observations.forEach { observation ->
            val configured = properties.configuredPlanTypes[observation.vendorId]?.takeIf(String::isNotBlank)
            val source = when {
                observation.planType != null -> SubscriptionPlanSource.MEASURED
                configured != null -> SubscriptionPlanSource.CONFIGURED
                else -> SubscriptionPlanSource.UNKNOWN
            }
            store.append(workerId, StoredSubscriptionUsage(observation.copy(planType = observation.planType ?: configured), source))
        }
    }

    private fun validate(value: SubscriptionUsageObservation, now: Instant) {
        if (!value.vendorId.matches(VENDOR) || !value.accountKey.matches(ACCOUNT) || !value.limitKey.matches(LIMIT)) throw invalid("Vendor, account or limit key is invalid.")
        if (value.planType?.matches(LIMIT) == false || value.limitLabel?.let { it.isBlank() || it.length > 160 } == true) throw invalid("Plan or limit label is invalid.")
        if (!value.usedPercent.isFinite() || value.usedPercent !in 0.0..10_000.0) throw invalid("Percentage is invalid.")
        if (value.windowMinutes?.let { it !in 1..527_040 } == true) throw invalid("Window duration is invalid.")
        if (value.observedAt.isAfter(now.plusSeconds(60)) || value.observedAt.isBefore(now.minus(1, ChronoUnit.DAYS))) throw invalid("Observation time is invalid.")
        if (value.resetsAt?.isAfter(value.observedAt.plus(366, ChronoUnit.DAYS)) == true) throw invalid("Reset time is invalid.")
    }

    private fun invalid(message: String) = ApiException("INVALID_SUBSCRIPTION_USAGE", message)

    fun load(hours: Int, now: Instant = Instant.now()): SubscriptionUsageResponse {
        val bucket = BUCKET_MINUTES[hours] ?: throw ApiException("INVALID_PERIOD", "Choose 24, 168, 720 or 2160 hours.")
        val from = now.minus(hours.toLong(), ChronoUnit.HOURS)
        val windowsFrom = now.minus(WINDOW_DAYS.toLong(), ChronoUnit.DAYS)
        val stored = store.since(windowsFrom)
        val accounts = stored.groupBy { it.value.vendorId to it.value.accountKey }.map { (account, rows) ->
            val latest = rows.maxBy { it.value.observedAt }
            val plan = latest.value.planType
            val known = properties.subscriptionPlans.firstOrNull { it.vendorId == account.first && it.planType == plan }
            SubscriptionAccountUsage(
                account.first, account.second, known?.label?.takeIf(String::isNotBlank) ?: plan ?: "Abonnement onbekend", latest.planSource, latest.value.observedAt,
                rows.groupBy { it.value.limitKey }.values.map { limit(it.map(StoredSubscriptionUsage::value), plan, from, windowsFrom, bucket, now) }
                    .sortedWith(compareBy({ it.limitType }, { it.limitKey })),
                plan,
                known?.takeIf { it.target.isNotBlank() }?.let {
                    SubscriptionDowngrade(it.target, it.factor, it.official, it.source.takeIf(String::isNotBlank), it.note.takeIf(String::isNotBlank))
                },
            )
        }
        val offered = workers.registeredWorkers().flatMap { it.view.executors }.filter { it.mode == ExecutionMode.SUBSCRIPTION }.map { it.vendorId }.toSet()
        return SubscriptionUsageResponse(now, hours, from, maxOf(bucket * 3, MINIMUM_GAP_MINUTES), WINDOW_DAYS, accounts, (offered - accounts.map { it.vendorId }.toSet()).sorted())
    }

    private fun limit(rows: List<SubscriptionUsageObservation>, plan: String?, from: Instant, windowsFrom: Instant, bucketMinutes: Int, now: Instant): SubscriptionLimitUsage {
        val indexed = indexWindows(rows)
        val last = rows.last()
        // A reset after the last reading makes the old percentage stale; zero would be a guess.
        val current = last.takeIf { it.resetsAt?.isAfter(now) != false && (it.resetsAt != null || Duration.between(it.observedAt, now) < UNDATED_VALIDITY) }
        val series = indexed.filter { !it.second.observedAt.isBefore(from) }
            .groupBy { (window, row) -> window to Math.floorDiv(row.observedAt.epochSecond, bucketMinutes * 60L) }
            // Thin out with a real reading (the highest), never with an average.
            .map { (key, group) -> group.maxBy { it.second.usedPercent }.second.let { SubscriptionUsagePoint(it.observedAt, it.usedPercent, key.first) } }
        val windows = indexed.filter { !it.second.observedAt.isBefore(windowsFrom) && it.second.planType == plan }.groupBy({ it.first }, { it.second }).values.map { window ->
            val peak = window.maxBy { it.usedPercent }
            SubscriptionUsageWindow(window.first().observedAt, window.last().observedAt, peak.usedPercent, peak.observedAt, window.last().resetsAt)
        }
        return SubscriptionLimitUsage(
            last.limitKey, last.limitType, last.observedAt, last.source, series, windows,
            current?.usedPercent, current?.resetsAt, last.limitLabel, last.windowMinutes,
        )
    }

    companion object {
        const val WINDOW_DAYS = 90
        private const val MAX_OBSERVATIONS = 100
        private const val MINIMUM_GAP_MINUTES = 20
        private val UNDATED_VALIDITY: Duration = Duration.ofMinutes(30)
        private val RESET_TOLERANCE: Duration = Duration.ofMinutes(5)
        private val BUCKET_MINUTES = mapOf(24 to 1, 168 to 20, 720 to 60, 2160 to 180)
        private val VENDOR = Regex("[a-z][a-z0-9-]{0,99}")
        private val ACCOUNT = Regex("[a-z0-9][a-z0-9_-]{0,99}")
        private val LIMIT = Regex("[a-z0-9][a-z0-9_.:-]{0,99}")

        /**
         * Numbers the limit windows in chronological readings. Providers report slightly varying
         * reset times, and an unused window keeps moving its reset forward; neither is a reset.
         */
        internal fun indexWindows(rows: List<SubscriptionUsageObservation>): List<Pair<Int, SubscriptionUsageObservation>> {
            var window = 0
            return rows.mapIndexed { index, row ->
                if (index > 0 && startsNewWindow(rows[index - 1], row)) window++
                window to row
            }
        }

        private fun startsNewWindow(previous: SubscriptionUsageObservation, next: SubscriptionUsageObservation): Boolean {
            if (previous.planType != next.planType) return true
            val previousReset = previous.resetsAt
            val nextReset = next.resetsAt
            val dropped = next.usedPercent < previous.usedPercent
            if (previousReset == null || nextReset == null) return dropped || (previousReset != null && !next.observedAt.isBefore(previousReset))
            if (!nextReset.isAfter(previousReset.plus(RESET_TOLERANCE))) return false
            return dropped || !next.observedAt.isBefore(previousReset.minus(RESET_TOLERANCE))
        }
    }
}
