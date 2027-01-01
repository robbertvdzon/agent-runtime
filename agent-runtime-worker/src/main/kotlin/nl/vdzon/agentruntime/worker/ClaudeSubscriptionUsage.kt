package nl.vdzon.agentruntime.worker

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import nl.vdzon.agentruntime.contracts.v2.SubscriptionLimitType
import nl.vdzon.agentruntime.contracts.v2.SubscriptionUsageObservation
import nl.vdzon.agentruntime.contracts.v2.SubscriptionUsageSource
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

private const val FIVE_HOURS = 300
private const val WEEK = 10_080

/**
 * Claude Code reports `rate_limit_info.unifiedWindows` with every changed rate limit, also for the
 * inference-only token of `claude setup-token`. Utilization is a fraction, where 1.0 is the limit.
 */
internal class ClaudeRunUsageReader(private val accountAlias: String, private val mapper: ObjectMapper) : RunSubscriptionUsageReader {
    override val vendorId = "anthropic"

    override fun read(line: String, observedAt: Instant): List<SubscriptionUsageObservation> {
        if (EVENT !in line) return emptyList()
        val event = mapper.readTree(line)
        if (event.path("type").asText() != EVENT) return emptyList()
        val info = event.path("rate_limit_info")
        val windows = info.path("unifiedWindows").fields().asSequence().associate { it.key to it.value }
        // Older CLI versions only report the representative window, and only near its limit.
        val reported = windows.ifEmpty { mapOf(info.path("rateLimitType").asText() to info) }
        return reported.mapNotNull { (key, window) ->
            val fraction = window.path("utilization").takeIf(JsonNode::isNumber)?.asDouble() ?: return@mapNotNull null
            val (type, minutes, label) = when (key) {
                "five_hour" -> Triple(SubscriptionLimitType.FIVE_HOUR, FIVE_HOURS, null)
                "seven_day" -> Triple(SubscriptionLimitType.WEEK, WEEK, null)
                "seven_day_opus" -> Triple(SubscriptionLimitType.MODEL_WEEK, WEEK, "Week · Opus")
                "seven_day_sonnet" -> Triple(SubscriptionLimitType.MODEL_WEEK, WEEK, "Week · Sonnet")
                "seven_day_overage_included" -> Triple(SubscriptionLimitType.MODEL_WEEK, WEEK, "Week · modelspecifiek")
                else -> return@mapNotNull null
            }
            SubscriptionUsageObservation(
                vendorId, accountAlias, key, type, percent(fraction * 100), observedAt, SubscriptionUsageSource.CLAUDE_RATE_LIMIT_EVENT,
                limitLabel = label, windowMinutes = minutes,
                resetsAt = window.path("resetsAt").takeIf(JsonNode::isIntegralNumber)?.let { Instant.ofEpochSecond(it.asLong()) },
            )
        }
    }

    private companion object {
        const val EVENT = "rate_limit_event"
    }
}

/**
 * The documented `usage_report` of the local `/usage` command. It needs a claude.ai login with the
 * `user:profile` scope, so a `setup-token` is insufficient. [loginDirectory] is used by this probe
 * only and is mounted writable, because Claude Code rotates the login itself.
 */
internal class ClaudeUsageCommandProbe(
    private val loginDirectory: Path,
    private val accountAlias: String,
    private val mapper: ObjectMapper,
    private val runner: ProbeRunner,
) : SubscriptionUsageProbe {
    override val vendorId = "anthropic"

    override fun probe(): List<SubscriptionUsageObservation> {
        val lines = runner.run(
            "claude",
            listOf("-v", "$loginDirectory:/usage-login", "-e", "CLAUDE_CONFIG_DIR=/usage-login", "--entrypoint", "claude", DockerProbeRunner.IMAGE,
                "-p", "--no-session-persistence", "--output-format", "stream-json", "--verbose", "/usage"),
            "", Duration.ofSeconds(45),
        ) { line -> runCatching { mapper.readTree(line).path("type").asText() == "result" }.getOrDefault(false) }
        val limits = lines.asReversed().firstNotNullOfOrNull { line ->
            runCatching { mapper.readTree(line) }.getOrNull()?.path("usage_report")?.path("rate_limits")?.path("limits")?.takeIf(JsonNode::isArray)
        } ?: throw SubscriptionUsageUnavailable("the dedicated Claude login does not report plan usage")
        return parse(limits, Instant.now())
    }

    internal fun parse(limits: JsonNode, observedAt: Instant): List<SubscriptionUsageObservation> = limits.mapNotNull { row ->
        val percent = row.path("percent").takeIf(JsonNode::isNumber)?.asDouble() ?: return@mapNotNull null
        val scope = row.path("scope").let { it.path("model").path("display_name").asText("").ifBlank { it.path("surface").path("display_name").asText("") } }
        // Keys equal those of run events, so both sources continue the same line.
        val kind = row.path("kind").asText()
        val (key, type, minutes) = when {
            kind == "session" -> Triple("five_hour", SubscriptionLimitType.FIVE_HOUR, FIVE_HOURS)
            kind == "weekly_all" -> Triple("seven_day", SubscriptionLimitType.WEEK, WEEK)
            row.path("group").asText() == "weekly" -> Triple("seven_day:${slug(scope.ifBlank { kind })}", SubscriptionLimitType.MODEL_WEEK, WEEK)
            else -> Triple(slug(kind), SubscriptionLimitType.OTHER, null)
        }
        SubscriptionUsageObservation(
            vendorId, accountAlias, key, type, percent(percent), observedAt, SubscriptionUsageSource.CLAUDE_USAGE_COMMAND,
            limitLabel = if (type == SubscriptionLimitType.MODEL_WEEK) "Week · ${scope.ifBlank { kind }}".take(160) else null, windowMinutes = minutes,
            resetsAt = runCatching { OffsetDateTime.parse(row.path("resets_at").asText()).toInstant() }.getOrNull(),
        )
    }
}

internal fun slug(value: String): String = value.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(80).ifEmpty { "other" }

/** Two decimals are ample and avoid artifacts such as 56.99999999999999. */
internal fun percent(value: Double): Double = Math.round(value.coerceAtLeast(0.0) * 100) / 100.0
