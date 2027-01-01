package nl.vdzon.agentruntime.worker

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories

/**
 * Keeps the Codex login of this worker alive. Jobs only get a disposable copy, so a refresh inside a
 * job would be lost. Codex itself refreshes a private copy here, without a model call, and only a
 * verified result replaces the original. Refreshing well before the access token expires keeps
 * copies in running jobs usable. Never enable this for a login another program uses as well.
 */
internal class CodexLoginRefresh(
    private val source: Path,
    private val workRoot: Path,
    private val mapper: ObjectMapper,
    private val runner: ProbeRunner,
    private val now: () -> Instant = Instant::now,
) {
    private var lastProblem: String? = null

    fun start() {
        Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "codex-login-refresh").apply { isDaemon = true } }
            .scheduleWithFixedDelay(::check, 30, 3_600, TimeUnit.SECONDS)
    }

    internal fun check() {
        val problem = try {
            if (refreshIfDue()) println("The Codex login of this worker was refreshed.")
            null
        } catch (error: SubscriptionUsageUnavailable) {
            error.message
        } catch (error: Exception) {
            error.javaClass.simpleName
        }
        if (problem != null && problem != lastProblem) System.err.println("The Codex login could not be refreshed: $problem")
        lastProblem = problem
    }

    /** Returns true when a new login was stored. */
    internal fun refreshIfDue(): Boolean {
        val file = source.resolve("auth.json")
        val original = Files.readAllBytes(file)
        val before = mapper.readTree(original)
        val refreshedAt = lastRefresh(before) ?: throw SubscriptionUsageUnavailable("this is not a ChatGPT login")
        if (refreshedAt.isAfter(now().minus(REFRESH_AFTER))) return false

        // Reserve the destination first: a refreshed login that cannot be stored would be lost.
        val replacement = Files.createTempFile(source, ".auth-", ".json", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        val root = workRoot.resolve("codex-login-${UUID.randomUUID()}")
        try {
            root.createDirectories()
            val copy = isolateProviderCredentials(source, root, "CODEX")
            // Judge the file instead of the answer: Codex may have refreshed just before a timeout.
            val failure = runCatching {
                runner.run(
                    "codex-login",
                    listOf("-v", "$copy:/login", "-e", "CODEX_HOME=/login", "--entrypoint", "codex", DockerProbeRunner.IMAGE, "app-server"),
                    REQUESTS, Duration.ofSeconds(60),
                ) { line -> runCatching { mapper.readTree(line) }.getOrNull()?.let { it.path("id").asInt() == 2 && !it.has("method") } == true }
            }.exceptionOrNull()
            val result = Files.readAllBytes(copy.resolve("auth.json"))
            val after = runCatching { mapper.readTree(result) }.getOrNull()
            if (after == null || !isRefreshOf(before, after, refreshedAt))
                throw failure as? SubscriptionUsageUnavailable ?: SubscriptionUsageUnavailable("Codex did not renew it; sign in again on this worker")
            // Somebody signed in meanwhile; that login is newer than this one.
            if (!Files.readAllBytes(file).contentEquals(original)) return false
            Files.write(replacement, result)
            Files.move(replacement, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            Files.deleteIfExists(replacement)
            deleteTree(root)
        }
    }

    private fun isRefreshOf(before: JsonNode, after: JsonNode, refreshedAt: Instant): Boolean {
        val tokens = after.path("tokens")
        return lastRefresh(after)?.isAfter(refreshedAt) == true &&
            listOf("access_token", "refresh_token").all { tokens.path(it).asText("").isNotBlank() } &&
            tokens.path("account_id") == before.path("tokens").path("account_id")
    }

    private fun lastRefresh(auth: JsonNode): Instant? = runCatching { Instant.parse(auth.path("last_refresh").asText()) }.getOrNull()

    companion object {
        /** Codex refreshes by itself after about eight days; an access token is valid for ten. */
        private val REFRESH_AFTER: Duration = Duration.ofDays(5)
        private val REQUESTS = listOf(
            """{"id":1,"method":"initialize","params":{"clientInfo":{"name":"agent_runtime","title":"Agent Runtime","version":"1"}}}""",
            """{"method":"initialized"}""",
            """{"id":2,"method":"account/read","params":{"refreshToken":true}}""",
        ).joinToString("\n", postfix = "\n")
    }
}
