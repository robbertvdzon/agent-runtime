package nl.vdzon.agentruntime.worker

import nl.vdzon.agentruntime.contracts.ExecutionCredentialPolicy

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import nl.vdzon.agentruntime.contracts.Provider
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.UUID
import kotlin.io.path.*

data class WorkerConfig(
    val serverUrl: String,
    val token: String,
    val workerId: String,
    val workRoot: Path,
    val executionImage: String,
    val codexCredentials: Path?,
    val claudeCredentials: Path?,
    val claudeOauthToken: String?,
    val repositoryAliases: Map<String, String>,
    val projectCredentialsPath: Path,
    val projectCredentials: MutableMap<String, String>,
    val advertisedModels: Map<Provider, Set<String>>,
    val applicationSlots: Int = 6,
    val repositorySlots: Int = 2,
    val transcriptionSlots: Int = 1,
    val whisperBinary: Path = Path.of("/opt/homebrew/bin/whisper-cli"),
    val ffmpegBinary: Path = Path.of("/opt/homebrew/bin/ffmpeg"),
    val whisperModels: Map<String, Path> = emptyMap(),
    val whisperThreads: Int = 8,
    /**
     * Hoe lang een lopende uitvoering doorgaat terwijl de heartbeat naar de server faalt
     * (GOAWAY bij een router-reload, 503 tijdens een server-herstart). Pas daarna wordt de
     * poging als WORKER_ERROR afgebroken. Zie [heartbeatWithGrace].
     */
    val heartbeatGrace: Duration = Duration.ofSeconds(300),
    val mistralApiKey: String? = null,
    val mistralModels: Set<String> = emptySet(),
    val providerConcurrencyLimits: Map<String, Int> = emptyMap(),
    val ollamaModels: Set<String> = emptySet(),
    val ollamaBaseUrl: String = "http://host.docker.internal:11434/v1",
    val ollamaContextWindow: Int = 65536,
    /** Zero disables active probes; readings from regular runs continue. */
    val subscriptionUsageInterval: Duration = Duration.ofMinutes(5),
    /** Same alias on every worker that uses the same Claude account. */
    val claudeAccountAlias: String = "default",
    /** Optional logins used exclusively by the usage probes. */
    val claudeUsageLoginDir: Path? = null,
    val codexUsageLoginDir: Path? = null,
    /** Only for a login directory that no other program uses. */
    val codexLoginRefresh: Boolean = false,
) {
    init {
        require(applicationSlots + repositorySlots + transcriptionSlots in 1..256) { "Total worker slots must be between 1 and 256." }
        require(providerConcurrencyLimits.all { (vendor, limit) -> vendor.matches(Regex("[a-z][a-z0-9-]{0,99}")) && limit in 1..256 }) { "Invalid provider concurrency limits." }
        require(ollamaContextWindow in 65536..262144) { "Ollama context must be between 65536 and 262144 tokens." }
        require(ollamaModels.all { it.isNotBlank() && it.length <= 160 && !it.contains("cloud", ignoreCase = true) }) { "Only local Ollama models are supported." }
        val ollamaUri = URI.create(ollamaBaseUrl)
        require(ollamaUri.scheme in setOf("http", "https") && !ollamaUri.host.isNullOrBlank() && ollamaUri.userInfo == null && ollamaUri.query == null && ollamaUri.fragment == null) { "Invalid Ollama endpoint." }
        require(subscriptionUsageInterval.isZero || subscriptionUsageInterval >= Duration.ofMinutes(1)) { "The subscription usage interval must be 0 or at least 60 seconds." }
        require(claudeAccountAlias.matches(Regex("[a-z0-9][a-z0-9_-]{0,99}"))) { "The Claude account alias may contain lowercase letters, digits, - and _." }
        require(mistralModels.all { it == "glm-5-3" }) { "Only glm-5-3 is supported for Mistral." }
    }

    companion object {
        fun load(): WorkerConfig {
            val root = Path.of(System.getProperty("user.dir"))
            val values = EnvFiles.load(root)
            val projectCredentials = ProjectCredentials.load(root.resolve("project-credentials.env"))
            fun required(name: String) = values[name]?.takeIf(String::isNotBlank) ?: error("Missing required $name")
            fun models(name: String) = values[name]?.split(',')?.map(String::trim)?.filter(String::isNotBlank)?.toSet().orEmpty()
            val aliases = values.filterKeys { it.startsWith("AR_REPOSITORY_") && it.endsWith("_URL") }
                .mapKeys { (key, _) -> key.removePrefix("AR_REPOSITORY_").removeSuffix("_URL").lowercase().replace('_', '-') }
            val advertisedModels = buildMap {
                models("AR_CODEX_MODELS").takeIf(Set<String>::isNotEmpty)?.let { put(Provider.CODEX, it) }
                models("AR_CLAUDE_MODELS").takeIf(Set<String>::isNotEmpty)?.let { put(Provider.CLAUDE, it) }
            }
            return WorkerConfig(
                required("AR_SERVER_URL").removeSuffix("/"), required("AR_WORKER_TOKEN"),
                values["AR_WORKER_ID"]?.takeIf(String::isNotBlank) ?: InetAddress.getLocalHost().hostName,
                Path.of(values["AR_WORK_ROOT"] ?: "work/worker").toAbsolutePath().normalize(),
                values["AR_EXECUTION_IMAGE"] ?: "ghcr.io/robbertvdzon/agent-runtime-execution:main",
                values["AR_CODEX_CREDENTIALS_DIR"]?.takeIf(String::isNotBlank)?.let(Path::of),
                values["AR_CLAUDE_CREDENTIALS_DIR"]?.takeIf(String::isNotBlank)?.let(Path::of),
                values["AR_CLAUDE_OAUTH_TOKEN"]?.takeIf(String::isNotBlank),
                aliases, root.resolve("project-credentials.env"), java.util.concurrent.ConcurrentHashMap(projectCredentials),
                advertisedModels,
                parallelSlots(values, "AR_WORKER_APPLICATION_SLOTS", 6), parallelSlots(values, "AR_WORKER_REPOSITORY_SLOTS", 2), parallelSlots(values, "AR_WORKER_TRANSCRIPTION_SLOTS", 1),
                Path.of(values["AR_WHISPER_BINARY"]?.takeIf(String::isNotBlank) ?: "/opt/homebrew/bin/whisper-cli"),
                Path.of(values["AR_FFMPEG_BINARY"]?.takeIf(String::isNotBlank) ?: "/opt/homebrew/bin/ffmpeg"),
                whisperModels(values["AR_WHISPER_MODELS"]),
                slots(values, "AR_WHISPER_THREADS", 8),
                Duration.ofSeconds(slots(values, "AR_WORKER_HEARTBEAT_GRACE_SECONDS", 300).toLong()),
                values["AR_MISTRAL_API_KEY"]?.takeIf(String::isNotBlank),
                models("AR_MISTRAL_MODELS"),
                (if (models("AR_OLLAMA_MODELS").isEmpty()) emptyMap() else mapOf("ollama" to 1)) + providerLimits(values["AR_WORKER_PROVIDER_LIMITS"]),
                models("AR_OLLAMA_MODELS"),
                values["AR_OLLAMA_BASE_URL"] ?: "http://host.docker.internal:11434/v1",
                values["AR_OLLAMA_CONTEXT_WINDOW"]?.toIntOrNull() ?: 65536,
                Duration.ofSeconds(values["AR_SUBSCRIPTION_USAGE_INTERVAL_SECONDS"]?.takeIf(String::isNotBlank)?.let {
                    it.toLongOrNull() ?: error("AR_SUBSCRIPTION_USAGE_INTERVAL_SECONDS must be a number.")
                } ?: 300),
                values["AR_CLAUDE_ACCOUNT_ALIAS"]?.takeIf(String::isNotBlank) ?: "default",
                values["AR_CLAUDE_USAGE_LOGIN_DIR"]?.takeIf(String::isNotBlank)?.let(Path::of),
                values["AR_CODEX_USAGE_LOGIN_DIR"]?.takeIf(String::isNotBlank)?.let(Path::of),
                values["AR_CODEX_LOGIN_REFRESH"]?.takeIf(String::isNotBlank)?.let {
                    it.toBooleanStrictOrNull() ?: error("AR_CODEX_LOGIN_REFRESH must be true or false.")
                } ?: false,
            )
        }

        internal fun providerLimits(value: String?): Map<String, Int> = value?.takeIf(String::isNotBlank)?.split(',')?.associate { item ->
            val parts = item.trim().split('=', limit = 2)
            require(parts.size == 2) { "AR_WORKER_PROVIDER_LIMITS must use vendor=count pairs." }
            parts[0].trim() to (parts[1].trim().toIntOrNull() ?: error("Invalid provider slot count."))
        }.orEmpty()

        private fun parallelSlots(values: Map<String, String>, name: String, default: Int): Int =
            values[name]?.takeIf(String::isNotBlank)?.let { raw ->
                raw.toIntOrNull()?.takeIf { it in 0..256 } ?: error("$name must be between 0 and 256.")
            } ?: default

        private fun slots(values: Map<String, String>, name: String, default: Int): Int =
            values[name]?.takeIf(String::isNotBlank)?.toIntOrNull()?.coerceIn(0, 32) ?: default

        internal fun whisperModels(value: String?): Map<String, Path> = value.orEmpty().split(',').map(String::trim).filter(String::isNotBlank)
            .mapNotNull { entry -> entry.split('=', limit = 2).takeIf { it.size == 2 && it[0].isNotBlank() && it[1].isNotBlank() }?.let { it[0].trim() to Path.of(it[1].trim()) } }
            .toMap()
    }
}

fun main(args: Array<String>) {
    val config = WorkerConfig.load()
    SecretRedactor.configure(redactionValues(config.projectCredentials, config.claudeOauthToken) + listOfNotNull(config.mistralApiKey))
    config.workRoot.createDirectories()
    val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())
        .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    val bootId = UUID.randomUUID().toString()
    val providers = buildSet {
        if (config.codexCredentials?.exists() == true) add(Provider.CODEX)
        if (!config.claudeOauthToken.isNullOrBlank() || config.claudeCredentials?.exists() == true) add(Provider.CLAUDE)
    }
    require(providers.isNotEmpty() || config.ollamaModels.isNotEmpty() || (!config.mistralApiKey.isNullOrBlank() && config.mistralModels.isNotEmpty())) { "No provider credentials configured." }
    println("Agent Runtime worker ${config.workerId} online with ${providers.joinToString()}.")
    val v2Executor = V2WorkerExecutor(config, mapper, bootId, WorkerSlots(config.applicationSlots, config.repositorySlots, config.transcriptionSlots).total)
    // Werkmappen van een vorige workerrun horen bij attempts die de server zelf laat verlopen.
    cleanupOrphanAttempts(config.workRoot, emptySet())
    v2Executor.register()
    v2Executor.startSubscriptionUsage()
    config.codexCredentials?.takeIf { config.codexLoginRefresh }?.let { CodexLoginRefresh(it, config.workRoot, mapper, DockerProbeRunner(config.executionImage)).start() }
    val slots = WorkerSlots(config.applicationSlots, config.repositorySlots, config.transcriptionSlots)
    val pool = java.util.concurrent.Executors.newCachedThreadPool { runnable -> Thread(runnable, "v2-job").apply { isDaemon = false } }
    println("Agent Runtime worker slots: application=${config.applicationSlots}, repository=${config.repositorySlots}, transcription=${config.transcriptionSlots}.")
    while (!Thread.currentThread().isInterrupted) {
        try {
            val refreshed = try { ProjectCredentials.load(config.projectCredentialsPath) } catch (error: Exception) {
                val hadKeys = config.projectCredentials.isNotEmpty()
                config.projectCredentials.clear()
                SecretRedactor.configure(redactionValues(emptyMap(), config.claudeOauthToken) + listOfNotNull(config.mistralApiKey))
                if (hadKeys) v2Executor.register()
                throw error
            }
            if (refreshed != config.projectCredentials) {
                val keysChanged = refreshed.keys != config.projectCredentials.keys
                config.projectCredentials.putAll(refreshed); config.projectCredentials.keys.retainAll(refreshed.keys)
                SecretRedactor.configure(redactionValues(refreshed, config.claudeOauthToken) + listOfNotNull(config.mistralApiKey))
                if (keysChanged) v2Executor.register()
            }
            // Zonder lopend werk houdt de worker doorlopend één vraag om werk open (long-polling): de
            // server antwoordt zodra er een job is, dus die wordt vrijwel direct opgepakt.
            val idle = slots.activeTotal() == 0
            val asked = System.nanoTime()
            val claimed = slots.claimPlan().firstNotNullOfOrNull { filter ->
                v2Executor.claim(filter.jobKinds, filter.taskTypes, if (idle) IDLE_CLAIM_WAIT_SECONDS else 0)
            }
            if (claimed != null) {
                val slot = slots.classOf(claimed.job)
                slots.acquire(slot)
                pool.execute { try { v2Executor.execute(claimed) } finally { slots.release(slot) } }
            } else if (!idle || System.nanoTime() - asked < 500_000_000L) {
                // Met lopend werk wacht de vraag niet, en een vraag die direct leeg terugkomt (alle plekken bezet) mag geen strakke lus worden.
                Thread.sleep(1_000)
            }
        } catch (error: Exception) {
            System.err.println("Worker loop temporarily unavailable: ${safe(error.message)}")
            Thread.sleep(5_000)
        }
    }
}

/**
 * Hoe lang een vraag om werk openstaat als de worker niets te doen heeft. Korter dan de 25 seconden
 * die de server toestaat en dan de time-outs van de HTTP-client (35 s) en de route ervoor.
 */
const val IDLE_CLAIM_WAIT_SECONDS = 20

enum class WorkerSlotClass { APPLICATION, REPOSITORY, TRANSCRIPTION }

data class WorkerClaimFilter(val jobKinds: Set<nl.vdzon.agentruntime.contracts.v2.JobKind>?, val taskTypes: Set<nl.vdzon.agentruntime.contracts.v2.TaskType>?)

/** Local slot accounting per job class, so short application jobs never wait behind long repository jobs. */
class WorkerSlots(application: Int, repository: Int, transcription: Int) {
    private val limits = mapOf(WorkerSlotClass.APPLICATION to application, WorkerSlotClass.REPOSITORY to repository, WorkerSlotClass.TRANSCRIPTION to transcription)
    private val active = WorkerSlotClass.entries.associateWith { 0 }.toMutableMap()

    val total: Int get() = limits.values.sum().coerceIn(1, 32)

    fun classOf(job: nl.vdzon.agentruntime.contracts.v2.JobView): WorkerSlotClass = when {
        job.taskType == nl.vdzon.agentruntime.contracts.v2.TaskType.TRANSCRIPTION -> WorkerSlotClass.TRANSCRIPTION
        job.jobKind == nl.vdzon.agentruntime.contracts.v2.JobKind.REPOSITORY_WORK -> WorkerSlotClass.REPOSITORY
        else -> WorkerSlotClass.APPLICATION
    }

    @Synchronized fun activeTotal(): Int = active.values.sum()
    @Synchronized fun acquire(slot: WorkerSlotClass) { active[slot] = active.getValue(slot) + 1 }
    @Synchronized fun release(slot: WorkerSlotClass) { active[slot] = (active.getValue(slot) - 1).coerceAtLeast(0) }

    /** One unfiltered claim when every class has room; otherwise one filtered claim per class with a free slot. */
    @Synchronized fun claimPlan(): List<WorkerClaimFilter> {
        val free = WorkerSlotClass.entries.filter { active.getValue(it) < limits.getValue(it) }
        val configured = WorkerSlotClass.entries.filter { limits.getValue(it) > 0 }
        if (free.isEmpty()) return emptyList()
        if (free.size == WorkerSlotClass.entries.size) return listOf(WorkerClaimFilter(null, null))
        return free.filter { it in configured }.map(::filterFor)
    }

    private fun filterFor(slot: WorkerSlotClass): WorkerClaimFilter = when (slot) {
        WorkerSlotClass.APPLICATION -> WorkerClaimFilter(setOf(nl.vdzon.agentruntime.contracts.v2.JobKind.APPLICATION_WORK), nl.vdzon.agentruntime.contracts.v2.TaskType.entries.filter { it != nl.vdzon.agentruntime.contracts.v2.TaskType.TRANSCRIPTION }.toSet())
        WorkerSlotClass.REPOSITORY -> WorkerClaimFilter(setOf(nl.vdzon.agentruntime.contracts.v2.JobKind.REPOSITORY_WORK), null)
        WorkerSlotClass.TRANSCRIPTION -> WorkerClaimFilter(null, setOf(nl.vdzon.agentruntime.contracts.v2.TaskType.TRANSCRIPTION))
    }
}

class JobFailure(val code: String, message: String, val retryable: Boolean) : RuntimeException(message)

object EnvFiles {
    fun load(root: Path): Map<String, String> {
        val result = linkedMapOf<String, String>()
        root.resolve("properties.default.env").takeIf(Path::exists)?.let {
            result.putAll(SecureEnvFiles.parse(it, Regex("[A-Z][A-Z0-9_]*")))
        }
        val local = root.resolve("properties.env")
        require(local.exists()) { "$local is required for a laptop worker" }
        SecureEnvFiles.requireOwnerOnly(local)
        result.putAll(SecureEnvFiles.parse(local, Regex("[A-Z][A-Z0-9_]*")))
        result.putAll(System.getenv())
        return result
    }
}

object ProjectCredentials {
    private val name = Regex("[A-Z][A-Z0-9_]*__[A-Z][A-Z0-9_]*")
    private val forbiddenPrefixes = setOf("AR", "CODEX", "CLAUDE", "OPENAI", "ANTHROPIC", "GITHUB", "GH")

    fun load(path: Path): Map<String, String> {
        if (!path.exists()) return emptyMap()
        SecureEnvFiles.requireOwnerOnly(path)
        return SecureEnvFiles.parse(path, name).also { values ->
            values.keys.forEach { key -> require(key.substringBefore("__") !in forbiddenPrefixes) { "Forbidden project credential key $key" } }
        }.filterKeys(ExecutionCredentialPolicy::allows)
    }
}

object SecureEnvFiles {
    fun requireOwnerOnly(path: Path) {
        require(!path.isSymbolicLink() && path.isRegularFile()) { "$path must be a regular non-symlink file" }
        runCatching { Files.getPosixFilePermissions(path) }.getOrNull()?.let { permissions ->
            require(permissions.none { it.name.startsWith("GROUP_") || it.name.startsWith("OTHERS_") }) { "$path must have mode 0600" }
            require(PosixFilePermission.OWNER_READ in permissions && PosixFilePermission.OWNER_WRITE in permissions) { "$path must be owner-readable and owner-writable" }
        }
    }

    fun parse(path: Path, keyPattern: Regex): Map<String, String> {
        val result = linkedMapOf<String, String>()
        path.readLines().forEachIndexed { index, line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) return@forEachIndexed
            require('=' in trimmed) { "Invalid env line ${index + 1} in $path" }
            val (rawKey, rawValue) = trimmed.split('=', limit = 2)
            val key = rawKey.trim()
            require(keyPattern.matches(key)) { "Invalid env key $key in $path" }
            require(key !in result) { "Duplicate env key $key in $path" }
            val value = rawValue.trim().removeSurrounding("\"").removeSurrounding("'")
            require('\n' !in value && '\r' !in value && '\u0000' !in value) { "Invalid control character in $key" }
            result[key] = value
        }
        return result
    }
}

object SecretRedactor {
    @Volatile private var values: List<String> = emptyList()
    fun configure(secretValues: Collection<String>) { values = protectedValues(secretValues) }
    fun clean(value: String): String = values.fold(value) { current, secret -> current.replace(secret, "[REDACTED]") }
    fun contains(value: String): Boolean = values.any(value::contains)
    fun contains(value: ByteArray): Boolean = values.any { secret -> value.indexOfSubsequence(secret.toByteArray()) >= 0 }
    fun contains(value: String, secretValues: Collection<String>): Boolean = protectedValues(secretValues).any(value::contains)
    fun contains(value: ByteArray, secretValues: Collection<String>): Boolean = protectedValues(secretValues)
        .any { secret -> value.indexOfSubsequence(secret.toByteArray()) >= 0 }

    private fun protectedValues(secretValues: Collection<String>): List<String> =
        secretValues.filter { it.length >= 4 }.distinct().sortedByDescending(String::length)
}

object ProjectCredentialPolicy {
    private val sensitiveSegments = setOf("PASSWORD", "TOKEN", "SECRET", "KEY", "KUBECONFIG", "CREDENTIAL", "CREDENTIALS")
    private val sensitiveUrlParameter = Regex("(?i)(?:[?&]|^)(?:password|token|secret|api[_-]?key)=")

    fun isSensitive(key: String, value: String): Boolean {
        val name = key.substringAfter("__", key)
        if (name.split('_').any(sensitiveSegments::contains)) return true
        if (!name.endsWith("URL")) return false
        if (sensitiveUrlParameter.containsMatchIn(value)) return true
        val uriValue = value.removePrefix("jdbc:")
        return runCatching { !URI.create(uriValue).rawUserInfo.isNullOrBlank() }.getOrDefault(false)
    }
}

fun selectedSensitiveValues(environmentKeys: Collection<String>, projectCredentials: Map<String, String>): List<String> =
    environmentKeys.mapNotNull { key ->
        projectCredentials[key]?.takeIf { value -> ProjectCredentialPolicy.isSensitive(key, value) }
    }

fun redactionValues(projectCredentials: Map<String, String>, providerSecret: String?): List<String> =
    projectCredentials.mapNotNull { (key, value) -> value.takeIf { ProjectCredentialPolicy.isSensitive(key, it) } } +
        listOfNotNull(providerSecret)

private fun ByteArray.indexOfSubsequence(needle: ByteArray): Int {
    if (needle.isEmpty() || needle.size > size) return -1
    for (start in 0..size - needle.size) {
        var matches = true
        for (offset in needle.indices) if (this[start + offset] != needle[offset]) { matches = false; break }
        if (matches) return start
    }
    return -1
}

fun redact(value: String?, maxLength: Int): String = SecretRedactor.clean(value.orEmpty())
    .replace(Regex("(?i)bearer\\s+[^\\s]+"), "Bearer [REDACTED]")
    .replace(Regex("(?i)(token|secret|password|api[_-]?key)\\s*[:=]\\s*[^\\s,;]+"), "$1=[REDACTED]")
    .take(maxLength)

fun safe(value: String?): String = redact(value, 2_000)

fun deleteTree(path: Path) {
    if (!path.exists()) return
    Files.walk(path).use { paths -> paths.forEach { candidate ->
        if (!candidate.isSymbolicLink() && candidate.isDirectory()) {
            runCatching {
                val permissions = Files.getPosixFilePermissions(candidate).toMutableSet()
                permissions += setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                Files.setPosixFilePermissions(candidate, permissions)
            }
        }
    } }
    Files.walk(path).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
}

fun safeStack(error: Throwable): String = error.stackTrace.take(8)
    .joinToString(" <- ") { frame -> "${frame.className}.${frame.methodName}(${frame.fileName}:${frame.lineNumber})" }

fun cleanupOrphanAttempts(workRoot: Path, activeJobIds: Set<String>) {
    if (!workRoot.exists()) return
    Files.list(workRoot).use { paths -> paths
        .filter { it.isDirectory() && it.fileName.toString() != "journal" && it.fileName.toString() !in activeJobIds }
        .forEach { runCatching { deleteTree(it) } }
    }
}
