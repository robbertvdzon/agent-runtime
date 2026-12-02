package nl.vdzon.agentruntime.contracts.v2

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.validation.Valid
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.Instant
import java.time.LocalDate

enum class JobKind { APPLICATION_WORK, REPOSITORY_WORK }
enum class TaskType { STRUCTURED_GENERATION, REPOSITORY_AGENT, TRANSCRIPTION, SPEECH_SYNTHESIS, WEB_SEARCH, EMBEDDING, IMAGE_GENERATION }
enum class ExecutionMode { SUBSCRIPTION, API, MOCK, LOCAL }
enum class JobStatus { QUEUED, WAITING_FOR_WORKER, RUNNING, SUCCEEDED, FAILED, CANCELLED }
enum class AttemptReason { INITIAL, INVALID_OUTPUT, PROVIDER_ERROR, TECHNICAL_ERROR }
enum class AttemptStatus { RUNNING, SUCCEEDED, FAILED, INVALID_OUTPUT, ABANDONED, CANCELLED }
enum class UsageQuality { COMPLETE, PARTIAL, UNAVAILABLE, MOCK }
enum class UsageMetric { INPUT_TOKENS, CACHED_INPUT_TOKENS, CACHE_WRITE_TOKENS, OUTPUT_TOKENS, REASONING_TOKENS, AUDIO_INPUT_SECONDS, AUDIO_OUTPUT_SECONDS, CHARACTERS, SEARCH_REQUESTS, EXTRACT_REQUESTS, IMAGES }
enum class UsageUnit { TOKEN, SECOND, CHARACTER, REQUEST, IMAGE }
enum class UsageSource { PROVIDER_REPORTED, WORKER_MEASURED, MOCK }
enum class InputRole { SOURCE, CONTEXT, PROMPT, IMAGE, AUDIO, VIDEO, DOCUMENT }
enum class EventType { JOB_STATUS_CHANGED, ATTEMPT_STARTED, ATTEMPT_FINISHED, RETRY_SCHEDULED, PROGRESS_UPDATED, LOG_MESSAGE, OUTPUT_OBJECT_READY, JOB_FINISHED, PROVIDER_LIMIT_OBSERVED }
enum class ProviderLimitKind { SHORT_WINDOW, WEEK, MONTH, UNKNOWN }
enum class ProviderLimitSource { PROVIDER_STRUCTURED, PROVIDER_ERROR }

/** Observations describe provider evidence, never an inferred remaining subscription budget. */
data class ProviderLimitObservation(
    @field:NotBlank @field:Size(max = 160) val eventId: String,
    val kind: ProviderLimitKind,
    val observedAt: Instant,
    val blocked: Boolean = true,
    val resetsAt: Instant? = null,
    @field:Min(0) @field:Max(31_536_000) val retryAfterSeconds: Long? = null,
    @field:Min(100) @field:Max(599) val httpStatus: Int? = null,
    @field:Pattern(regexp = "[A-Za-z0-9_.:-]{1,120}") val providerCode: String? = null,
    val source: ProviderLimitSource,
)

data class AppendProviderLimitRequest(val fencingToken: String, @field:Valid val observation: ProviderLimitObservation)
enum class LogKind { AGENT_TEXT, REASONING_SUMMARY, TOOL_CALL, TOOL_OUTPUT, SYSTEM }
enum class CostKind { DIRECT, CALCULATED, API_EQUIVALENT, ALLOCATED }
enum class CostStatus { ESTIMATED, FINAL, RECONCILED }
enum class AllocationMethod { NONE, WEIGHTED_TOKENS, REPORTED_QUOTA_UNITS }
enum class SubscriptionStatus { OPEN, ALLOCATED, FINAL }
enum class RepositoryPublicationMode { NONE, COMMIT_AND_PUSH }
enum class RepositoryPublicationStatus { NONE, NO_CHANGES, PUSHED }
enum class RepositoryPublicationIntentStatus { PREPARED, PUSHED, FINALIZED }
enum class VerificationMode { NONE, REPOSITORY_CONFIG }
enum class VerificationStatus { PASSED, FAILED, SKIPPED, CONFIG_MISSING, CONFIG_INVALID, TIMEOUT }
enum class VerificationCommandStatus { PASSED, FAILED, TIMEOUT, SKIPPED }

/** Ollama uses vendorId="ollama", mode=API; LOCAL remains the native transcription route. */
data class ExecutionSelection(
    @field:Pattern(regexp = "[a-z][a-z0-9-]{0,99}") val vendorId: String,
    @field:NotBlank @field:Size(max = 160) val model: String,
    val mode: ExecutionMode,
)

data class InputObjectRef(
    @field:Pattern(regexp = "[0-9a-fA-F-]{36}") val objectId: String,
    @field:Pattern(regexp = "[a-z][a-z0-9-]{0,99}") val name: String,
    val role: InputRole,
)

data class JobInput(
    @field:NotBlank @field:Size(max = 65_536) val instruction: String,
    @field:Valid @field:Size(max = 50) val objects: List<InputObjectRef> = emptyList(),
)

data class OutputArtifactDeclaration(
    @field:Pattern(regexp = "[a-z][a-z0-9-]{0,99}") val name: String,
    val required: Boolean,
    @field:NotEmpty @field:Size(max = 20) val mimeTypes: Set<@NotBlank String>,
    @field:Min(1) @field:Max(2_147_483_648L) val maxBytes: Long? = null,
)

data class OutputContract(
    val resultSchema: JsonNode? = null,
    @field:Valid @field:Size(max = 50) val artifacts: List<OutputArtifactDeclaration> = emptyList(),
)

data class RepositorySnapshot(
    @field:Pattern(regexp = "https://.+") val url: String,
    @field:Pattern(regexp = "[0-9a-fA-F]{40}") val commitSha: String,
)

data class RepositoryCheckout(
    @field:Pattern(regexp = "[a-z][a-z0-9-]{0,99}") val alias: String,
    @field:NotBlank @field:Size(max = 240) val branch: String,
    val publicationMode: RepositoryPublicationMode,
    /** Alleen de MCP-tenant: worker maakt een ontbrekende mcp/-branch vanaf deze remote branch. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Size(max = 240) val createFromBranch: String? = null,
)

data class RepositoryResult(
    @field:Pattern(regexp = "[a-z][a-z0-9-]{0,99}") val alias: String,
    @field:NotBlank @field:Size(max = 240) val branch: String,
    @field:Pattern(regexp = "[0-9a-f]{40}") val checkoutCommitSha: String,
    val publicationStatus: RepositoryPublicationStatus,
    @field:Pattern(regexp = "[0-9a-f]{40}") val commitSha: String? = null,
    @field:Size(max = 20_000) val diffStat: String? = null,
)

data class JobVerification(
    val mode: VerificationMode = VerificationMode.NONE,
    @field:Min(0) @field:Max(5) val maxRepairAttempts: Int = 3,
    @field:Size(max = 4_000) val repairInstruction: String? = null,
)

data class VerificationCommandResult(
    @field:NotBlank @field:Size(max = 160) val id: String,
    @field:NotEmpty @field:Size(max = 128) val argv: List<@NotBlank @Size(max = 1_000) String>,
    val status: VerificationCommandStatus,
    val exitCode: Int?,
    @field:Min(0) val durationMillis: Long,
    @field:Size(max = 20_000) val outputTail: String?,
)

data class VerificationResult(
    val status: VerificationStatus,
    @field:Min(1) val configVersion: Int?,
    @field:Min(1) @field:Max(6) val agentRounds: Int,
    @field:Valid @field:Size(max = 100) val commands: List<VerificationCommandResult> = emptyList(),
)

data class CreateJobRequest(
    @field:NotBlank @field:Size(max = 160) val idempotencyKey: String,
    val jobKind: JobKind,
    val taskType: TaskType,
    @field:Valid val execution: ExecutionSelection,
    @field:Valid val input: JobInput,
    @field:Valid val output: OutputContract,
    @field:Valid val repositorySnapshot: RepositorySnapshot? = null,
    @field:Valid val repositoryCheckout: RepositoryCheckout? = null,
    @field:Valid val verification: JobVerification? = null,
    @field:Size(max = 50) val environmentKeys: List<@Pattern(regexp = "[A-Z][A-Z0-9_]*__[A-Z][A-Z0-9_]*") String> = emptyList(),
    @field:Min(30) @field:Max(86_400) val executionTimeoutSeconds: Int = 3_600,
    @field:Valid val transcription: TranscriptionOptions? = null,
    @field:Valid val synthesis: SpeechSynthesisOptions? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) @field:Valid val reasoning: ReasoningOptions? = null,
)

/** Hoeveel het model redeneert voordat het antwoordt; zonder keuze geldt de standaard van de provider-CLI. */
enum class ReasoningEffort { LOW, MEDIUM, HIGH }

data class ReasoningOptions(val effort: ReasoningEffort)

data class TranscriptionOptions(
    @field:Pattern(regexp = "[a-z]{2}|auto") val language: String? = null,
)

data class SpeechSynthesisOptions(
    @field:Size(max = 100) val voice: String? = null,
    @field:DecimalMin("0.25") @field:DecimalMax("4.0") val speed: Double? = null,
)

data class CreateUploadRequest(
    @field:Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,254}") val filename: String,
    @field:NotBlank @field:Size(max = 160) val mimeType: String,
    @field:Min(1) @field:Max(2_147_483_648L) val sizeBytes: Long,
    @field:Pattern(regexp = "[0-9a-f]{64}") val sha256: String,
)

data class UploadView(
    val uploadId: String,
    val objectId: String,
    val state: String,
    val protocol: String = "RESUMABLE_PATCH",
    val chunkSizeBytes: Long,
    val uploadUrl: String,
    val offset: Long,
    val sizeBytes: Long,
    val expiresAt: Instant,
)

data class ObjectView(
    val objectId: String,
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256: String,
    val state: String,
    val createdAt: Instant,
    val readyAt: Instant?,
)

data class JobView(
    val id: String,
    val tenantId: String,
    val idempotencyKey: String,
    val jobKind: JobKind,
    val taskType: TaskType,
    val execution: ExecutionSelection,
    val status: JobStatus,
    val phase: String,
    val attemptCount: Int,
    val maxAttempts: Int,
    val progressPercent: Int?,
    val progressMessage: String?,
    val errorCode: String?,
    val errorMessage: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val completedAt: Instant?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val retryNotBefore: Instant? = null,
)

data class JobPage(val items: List<JobView>, val nextCursor: String? = null)

data class UsageMetricValue(val metric: UsageMetric, val quantity: String, val unit: UsageUnit)
data class CostValue(val kind: CostKind, val status: CostStatus, val amount: String, val currency: String)
data class UsageShareValue(val metric: UsageMetric, val percentage: String)
data class JobUsageSummary(
    val attemptCount: Int,
    val usageQuality: UsageQuality,
    val metrics: List<UsageMetricValue> = emptyList(),
    val costs: List<CostValue> = emptyList(),
)

data class OutputObjectView(
    val objectId: String,
    val name: String,
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256: String,
    val state: String,
    val createdAt: Instant,
    val readyAt: Instant,
    val downloadUrl: String,
)

data class JobResultView(
    val jobId: String,
    val result: JsonNode,
    val repositoryResult: RepositoryResult? = null,
    val verificationResult: VerificationResult? = null,
    val artifacts: List<OutputObjectView>,
    val usageSummary: JobUsageSummary,
    val completedAt: Instant,
)

data class AttemptView(
    val id: String,
    val jobId: String,
    val number: Int,
    val reason: AttemptReason,
    val status: AttemptStatus,
    val execution: ExecutionSelection,
    val providerRequestId: String?,
    val usageQuality: UsageQuality,
    val usageSummary: JobUsageSummary,
    val errorCode: String?,
    val startedAt: Instant,
    val completedAt: Instant?,
)

data class JobEventView(
    val sequence: Long,
    val jobId: String,
    val type: EventType,
    val phase: String?,
    val message: String?,
    val logKind: LogKind?,
    val logText: String?,
    val logStreamId: String?,
    val logFinal: Boolean?,
    val status: JobStatus?,
    val progressPercent: Int?,
    val createdAt: Instant,
    val attemptId: String? = null,
    val providerLimit: ProviderLimitObservation? = null,
)

data class JobEventPage(val items: List<JobEventView>, val nextSequence: Long?, val active: Boolean)
data class ContentDeletionView(val jobId: String, val status: String, val requestedAt: Instant, val completedAt: Instant?)

data class UsageSummaryRow(
    val dimensions: Map<String, String>,
    val jobCount: Long,
    val attemptCount: Long,
    val unknownUsageAttemptCount: Long,
    val metrics: List<UsageMetricValue>,
    val costs: List<CostValue>,
    val usageShares: List<UsageShareValue> = emptyList(),
)
data class UsageSummaryResponse(val from: Instant, val until: Instant, val rows: List<UsageSummaryRow>)

data class CreatePriceRateRequest(
    val vendorId: String, val model: String, val mode: ExecutionMode, val taskType: TaskType,
    val metric: UsageMetric, val unitSize: String, val unitPrice: String, val currency: String,
    val validFrom: Instant, val validUntil: Instant? = null, val sourceReference: String,
)
data class PriceRateView(
    val id: String, val version: Int, val vendorId: String, val model: String, val mode: ExecutionMode,
    val taskType: TaskType, val metric: UsageMetric, val unitSize: String, val unitPrice: String,
    val currency: String, val validFrom: Instant, val validUntil: Instant?, val sourceReference: String,
    val createdAt: Instant,
)
data class CreateSubscriptionPeriodRequest(
    val vendorId: String, val model: String, val periodStart: LocalDate, val periodEnd: LocalDate,
    val amount: String, val currency: String, val allocationMethod: AllocationMethod,
)
data class SubscriptionPeriodView(
    val id: String, val vendorId: String, val model: String, val periodStart: LocalDate,
    val periodEnd: LocalDate, val amount: String, val currency: String,
    val allocationMethod: AllocationMethod, val status: SubscriptionStatus, val createdAt: Instant,
)

data class ExecutorCapability(
    val vendorId: String,
    val model: String,
    val mode: ExecutionMode,
    @field:NotEmpty val taskTypes: Set<TaskType>,
)
data class WorkerRegistrationRequest(
    @field:NotBlank val workerId: String,
    @field:NotBlank val bootId: String,
    @field:Valid @field:NotEmpty @field:Size(max = 100) val executors: Set<ExecutorCapability>,
    @field:Size(max = 1_000) val availableEnvironmentKeys: Set<String> = emptySet(),
    @field:Size(max = 200) val availableRepositoryAliases: Set<@Pattern(regexp = "[a-z][a-z0-9-]{0,99}") String> = emptySet(),
    @field:Min(1) @field:Max(256) val maxConcurrency: Int = 1,
    val versions: Map<String, String> = emptyMap(),
    @field:Size(max = 100) val providerConcurrencyLimits: Map<@Pattern(regexp = "[a-z][a-z0-9-]{0,99}") String, @Min(1) @Max(256) Int> = emptyMap(),
)
data class WorkerView(
    val workerId: String,
    val bootId: String,
    val executors: Set<ExecutorCapability>,
    val availableRepositoryAliases: Set<String> = emptySet(),
    val maxConcurrency: Int,
    val lastHeartbeatAt: Instant,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val providerConcurrencyLimits: Map<String, Int> = emptyMap(),
)
data class ExecutionOptionView(
    val execution: ExecutionSelection,
    val taskTypes: Set<TaskType>,
    val available: Boolean,
    val matchingOnlineWorkers: Int,
    val lastSeenAt: Instant,
)
data class EnvironmentKeyOptionView(
    val name: String,
    val projectPrefix: String,
    val available: Boolean,
    val matchingOnlineWorkers: Int,
    val lastSeenAt: Instant,
)
data class RepositoryAliasOptionView(
    val alias: String,
    val available: Boolean,
    val matchingOnlineWorkers: Int,
    val lastSeenAt: Instant?,
)

data class CreateMockFixtureRequest(
    @field:NotBlank @field:Size(max = 100) val tenantId: String,
    @field:NotBlank @field:Size(max = 160) val idempotencyKey: String,
    val result: JsonNode? = null,
    @field:Size(max = 10) val outputSequence: List<@NotBlank @Size(max = 1_048_576) String> = emptyList(),
    @field:Size(max = 120) val errorCode: String? = null,
    @field:Size(max = 2_000) val errorMessage: String? = null,
    @field:Min(0) @field:Max(60_000) val delayMillis: Long = 0,
    @field:Size(max = 50) val outputArtifactNames: Set<@Pattern(regexp = "[a-z][a-z0-9-]{0,99}") String> = emptySet(),
    @field:Valid val repositoryResult: RepositoryResult? = null,
    @field:Valid val verificationResult: VerificationResult? = null,
    @field:Valid @field:Size(max = 100) val providerLimits: List<ProviderLimitObservation> = emptyList(),
)
data class MockFixtureView(
    val id: String,
    val tenantId: String,
    val idempotencyKey: String,
    val result: JsonNode?,
    val outputSequence: List<String>,
    val errorCode: String?,
    val errorMessage: String?,
    val delayMillis: Long,
    val outputArtifactNames: Set<String>,
    val repositoryResult: RepositoryResult?,
    val verificationResult: VerificationResult?,
    val createdAt: Instant,
    val providerLimits: List<ProviderLimitObservation> = emptyList(),
)
data class ClaimRequest(
    @field:NotBlank val bootId: String,
    @field:Valid @field:NotEmpty @field:Size(max = 100) val executors: Set<ExecutorCapability>,
    @field:Min(0) @field:Max(25) val waitSeconds: Int = 20,
    val jobKinds: Set<JobKind>? = null,
    val taskTypes: Set<TaskType>? = null,
)
data class ClaimedJob(
    val job: JobView,
    val attempt: AttemptView,
    val fencingToken: String,
    val leaseUntil: Instant,
    val attemptDeadline: Instant,
    val request: CreateJobRequest,
    val repositoryPublication: RepositoryPublicationIntentView? = null,
)
data class AttemptAuth(val attemptId: String, @field:NotBlank val fencingToken: String)
data class HeartbeatResponse(val accepted: Boolean, val cancelRequested: Boolean, val fenced: Boolean, val leaseUntil: Instant?)
data class ProgressRequest(val attemptId: String, val fencingToken: String, @field:NotBlank val phase: String, val percent: Int? = null, val message: String? = null)
data class CreateOutputUploadRequest(
    val attemptId: String, val fencingToken: String, val name: String, val filename: String,
    val mimeType: String, val sizeBytes: Long, val sha256: String,
)
data class AppendUsageRequest(
    val fencingToken: String, val eventId: String, val observedAt: Instant,
    @field:NotEmpty val metrics: List<UsageMetricValue>, val providerRequestId: String? = null,
    val source: UsageSource,
    val complete: Boolean = true,
)
data class AppendLogRequest(
    val fencingToken: String, val eventId: String, val kind: LogKind,
    @field:NotEmpty @field:Size(max = 8_192) val text: String,
    val streamId: String? = null, val final: Boolean = true, val observedAt: Instant,
)
data class SubmitResultRequest(
    val fencingToken: String,
    val result: JsonNode,
    @field:Size(max = 50) val outputObjectIds: Set<String> = emptySet(),
    @field:Valid val repositoryResult: RepositoryResult? = null,
    @field:Valid val verificationResult: VerificationResult? = null,
)
data class PrepareRepositoryPublicationRequest(
    val fencingToken: String,
    val result: JsonNode,
    @field:Size(max = 50) val outputObjectIds: Set<String> = emptySet(),
    @field:Valid val repositoryResult: RepositoryResult,
    @field:Valid val verificationResult: VerificationResult? = null,
)
data class ConfirmRepositoryPublicationRequest(
    val fencingToken: String,
    @field:Pattern(regexp = "[0-9a-f]{40}") val commitSha: String,
)
data class DiscardRepositoryPublicationRequest(
    val fencingToken: String,
    @field:Pattern(regexp = "[0-9a-f]{40}") val commitSha: String,
)
data class RepositoryPublicationIntentView(
    val jobId: String,
    val attemptId: String,
    val alias: String,
    val branch: String,
    val checkoutCommitSha: String,
    val intendedCommitSha: String,
    val status: RepositoryPublicationIntentStatus,
    val preparedAt: Instant,
    val pushedAt: Instant? = null,
)
data class ValidationError(val path: String, val code: String, val message: String)
data class OutputRejectedResponse(val code: String, val retryScheduled: Boolean, val validationErrors: List<ValidationError>)
data class FailAttemptRequest(
    val fencingToken: String, val errorCode: String, val message: String, val retryable: Boolean,
    @field:Valid @field:Size(max = 100) val providerLimits: List<ProviderLimitObservation> = emptyList(),
)
