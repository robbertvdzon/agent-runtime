package nl.vdzon.agentruntime.worker

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import nl.vdzon.agentruntime.contracts.v2.SubscriptionLimitType
import nl.vdzon.agentruntime.contracts.v2.SubscriptionUsageObservation
import nl.vdzon.agentruntime.contracts.v2.SubscriptionUsageSource
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.io.path.createDirectories

/**
 * Asks the Codex app-server for `account/rateLimits/read`, which makes no model call. The regular
 * login is only ever used as an isolated copy. A copy must not refresh the login, since that could
 * invalidate the original; a login close to its refresh moment is therefore skipped. A
 * [dedicatedLogin] belongs to this probe alone and may be refreshed in place.
 */
internal class CodexRateLimitProbe(
    private val source: Path,
    private val dedicatedLogin: Boolean,
    private val workRoot: Path,
    private val mapper: ObjectMapper,
    private val runner: ProbeRunner,
    private val now: () -> Instant = Instant::now,
) : SubscriptionUsageProbe {
    override val vendorId = "openai"

    override fun probe(): List<SubscriptionUsageObservation> {
        if (dedicatedLogin) return read(listOf("-v", "$source:/usage-login", "-e", "CODEX_HOME=/usage-login", "--entrypoint", "codex", DockerProbeRunner.IMAGE, "app-server"))
        requireUsableCopy()
        val root = workRoot.resolve("usage-probe-${UUID.randomUUID()}").createDirectories()
        try {
            val copy = isolateProviderCredentials(source, root, "CODEX")
            return read(listOf("-v", "$copy:/credential-source:ro", "--entrypoint", "bash", DockerProbeRunner.IMAGE, "-c",
                "umask 077; mkdir -p ~/.codex && cp /credential-source/auth.json ~/.codex/auth.json && exec codex app-server"))
        } finally {
            deleteTree(root)
        }
    }

    private fun read(arguments: List<String>): List<SubscriptionUsageObservation> {
        val lines = runner.run("codex", arguments, REQUESTS, Duration.ofSeconds(45)) { line -> response(line) != null }
        val answer = lines.firstNotNullOfOrNull(::response)?.path("result")?.takeIf(JsonNode::isObject)
            ?: throw SubscriptionUsageUnavailable("Codex did not return account limits; the login may have expired")
        return parse(answer, now())
    }

    private fun response(line: String): JsonNode? = runCatching { mapper.readTree(line) }.getOrNull()?.takeIf { it.path("id").asInt() == 2 && !it.has("method") }

    internal fun parse(result: JsonNode, observedAt: Instant): List<SubscriptionUsageObservation> {
        val account = result.path("accountId").asText("").takeIf(String::isNotBlank)?.let(::pseudonym) ?: "default"
        val snapshots = result.path("rateLimitsByLimitId").takeIf { it.isObject && !it.isEmpty }?.elements()?.asSequence()?.toList() ?: listOf(result.path("rateLimits"))
        return snapshots.flatMap { snapshot ->
            val limitId = snapshot.path("limitId").asText("").ifBlank { MAIN_LIMIT }
            listOf("primary", "secondary").mapNotNull { slot ->
                val window = snapshot.path(slot)
                val used = window.path("usedPercent").takeIf(JsonNode::isNumber)?.asDouble() ?: return@mapNotNull null
                val minutes = window.path("windowDurationMins").takeIf(JsonNode::isIntegralNumber)?.asInt()?.takeIf { it > 0 }
                val (key, standardType) = when (minutes) {
                    300 -> "five_hour" to SubscriptionLimitType.FIVE_HOUR
                    10_080 -> "seven_day" to SubscriptionLimitType.WEEK
                    null -> slot to SubscriptionLimitType.OTHER
                    else -> "window_$minutes" to SubscriptionLimitType.OTHER
                }
                val main = limitId == MAIN_LIMIT
                val name = snapshot.path("limitName").asText("").ifBlank { limitId }
                SubscriptionUsageObservation(
                    vendorId, account, if (main) key else "${slug(limitId)}:$key",
                    // A separate allowance must never pass for the general five-hour or weekly limit.
                    when { main -> standardType; standardType == SubscriptionLimitType.WEEK -> SubscriptionLimitType.MODEL_WEEK; else -> SubscriptionLimitType.OTHER },
                    percent(used), observedAt, SubscriptionUsageSource.CODEX_ACCOUNT_RATE_LIMITS,
                    planType = snapshot.path("planType").asText("").lowercase().takeIf { it.isNotBlank() && it != "unknown" && it != "null" },
                    limitLabel = if (main) null else "$name · ${when (minutes) { 300 -> "5 uur"; 10_080 -> "week"; else -> slot }}".take(160),
                    windowMinutes = minutes,
                    resetsAt = window.path("resetsAt").takeIf(JsonNode::isIntegralNumber)?.let { Instant.ofEpochSecond(it.asLong()) },
                )
            }
        }
    }

    /** One-way, so the provider account ID itself never leaves the worker. */
    private fun pseudonym(accountId: String) = "acct-" + MessageDigest.getInstance("SHA-256").digest("openai:$accountId".toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }

    private fun requireUsableCopy() {
        val auth = runCatching { mapper.readTree(source.resolve("auth.json").toFile()) }.getOrNull() ?: throw SubscriptionUsageUnavailable("Codex login file is unavailable")
        val expiry = runCatching {
            val payload = auth.path("tokens").path("access_token").asText().split('.')[1]
            Instant.ofEpochSecond(mapper.readTree(Base64.getUrlDecoder().decode(payload)).path("exp").asLong())
        }.getOrNull() ?: throw SubscriptionUsageUnavailable("Codex does not use a ChatGPT login")
        val refreshed = runCatching { Instant.parse(auth.path("last_refresh").asText()) }.getOrNull()
        if (expiry.isBefore(now().plus(EXPIRY_MARGIN)) || refreshed?.isBefore(now().minus(REFRESH_AGE)) == true)
            throw SubscriptionUsageUnavailable("the Codex login must be refreshed on this worker first")
    }

    companion object {
        private const val MAIN_LIMIT = "codex"
        private val EXPIRY_MARGIN: Duration = Duration.ofMinutes(15)
        /** Codex proactively refreshes a login after eight days. */
        private val REFRESH_AGE: Duration = Duration.ofHours(8 * 24 - 4)
        internal val REQUESTS = listOf(
            """{"id":1,"method":"initialize","params":{"clientInfo":{"name":"agent_runtime","title":"Agent Runtime","version":"1"}}}""",
            """{"method":"initialized"}""",
            """{"id":2,"method":"account/rateLimits/read"}""",
        ).joinToString("\n", postfix = "\n")
    }
}
