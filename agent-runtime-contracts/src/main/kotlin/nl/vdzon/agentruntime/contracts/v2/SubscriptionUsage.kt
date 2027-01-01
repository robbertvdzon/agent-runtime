package nl.vdzon.agentruntime.contracts.v2

import java.time.Instant

/** Which allowance a percentage belongs to. MODEL_WEEK is a weekly limit scoped to some models. */
enum class SubscriptionLimitType { FIVE_HOUR, WEEK, MODEL_WEEK, OTHER }

enum class SubscriptionUsageSource {
    /** `rate_limit_event` in the output of a regular Claude Code execution. */
    CLAUDE_RATE_LIMIT_EVENT,
    /** Local `/usage` command of Claude Code; no model call. */
    CLAUDE_USAGE_COMMAND,
    /** `account/rateLimits/read` of the Codex app-server; no model call. */
    CODEX_ACCOUNT_RATE_LIMITS,
}

enum class SubscriptionPlanSource { MEASURED, CONFIGURED, UNKNOWN }

/**
 * One provider-reported percentage. [accountKey] is a non-sensitive pseudonym that is equal on
 * every worker using the same account. [usedPercent] may exceed 100 when a limit is overrun.
 */
data class SubscriptionUsageObservation(
    val vendorId: String,
    val accountKey: String,
    val limitKey: String,
    val limitType: SubscriptionLimitType,
    val usedPercent: Double,
    val observedAt: Instant,
    val source: SubscriptionUsageSource,
    val planType: String? = null,
    val limitLabel: String? = null,
    val windowMinutes: Int? = null,
    val resetsAt: Instant? = null,
)

data class AppendSubscriptionUsageRequest(
    val bootId: String,
    val observations: List<SubscriptionUsageObservation>,
)

data class SubscriptionUsageResponse(
    val generatedAt: Instant,
    val rangeHours: Int,
    val from: Instant,
    /** Points further apart than this have missing measurements between them. */
    val maxGapMinutes: Int,
    /** Simulation windows always cover this many days, independent of the chart range. */
    val windowDays: Int,
    val accounts: List<SubscriptionAccountUsage>,
    /** Vendors offered by a registered worker in SUBSCRIPTION mode without any measurement. */
    val unmeasuredVendors: List<String>,
)

data class SubscriptionAccountUsage(
    val vendorId: String,
    val accountKey: String,
    val planLabel: String,
    val planSource: SubscriptionPlanSource,
    val lastObservedAt: Instant,
    val limits: List<SubscriptionLimitUsage>,
    val planType: String? = null,
    val simulation: SubscriptionDowngrade? = null,
)

data class SubscriptionLimitUsage(
    val limitKey: String,
    val limitType: SubscriptionLimitType,
    val lastObservedAt: Instant,
    val lastSource: SubscriptionUsageSource,
    val series: List<SubscriptionUsagePoint>,
    val windows: List<SubscriptionUsageWindow>,
    /** Absent when the measured window has reset since; the current percentage is then unknown. */
    val usedPercent: Double? = null,
    val resetsAt: Instant? = null,
    val limitLabel: String? = null,
    val windowMinutes: Int? = null,
)

/** A real measurement. [window] increases by one whenever the limit was reset. */
data class SubscriptionUsagePoint(val at: Instant, val usedPercent: Double, val window: Int)

/** Highest measurement within one limit window; only windows on the current plan are returned. */
data class SubscriptionUsageWindow(
    val firstObservedAt: Instant,
    val lastObservedAt: Instant,
    val peakPercent: Double,
    val peakObservedAt: Instant,
    val resetsAt: Instant? = null,
)

/** Configured estimate: percentage on [targetPlan] = measured percentage * [factor]. */
data class SubscriptionDowngrade(
    val targetPlan: String,
    val factor: Double,
    /** True only if the provider publishes this ratio. */
    val official: Boolean,
    val source: String? = null,
    val note: String? = null,
)

enum class ProviderUsageKind { SUBSCRIPTION, API, LOCAL }

data class ProviderUsageRow(
    val project: String,
    val vendorId: String,
    val model: String,
    val kind: ProviderUsageKind,
    val attemptCount: Long,
)
