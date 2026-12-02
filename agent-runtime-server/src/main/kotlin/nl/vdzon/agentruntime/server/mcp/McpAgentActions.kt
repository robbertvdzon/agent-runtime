package nl.vdzon.agentruntime.server.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import nl.vdzon.agentruntime.contracts.v2.*
import nl.vdzon.agentruntime.server.config.RuntimeProperties
import nl.vdzon.agentruntime.server.v2.*
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component

/** Geen vrije API-proxy: identiteit, tenant, uitvoermodus en credentialbeleid staan server-side vast. */
@Component
@ConditionalOnProperty(name = ["AR_MCP_ENABLED"], havingValue = "true")
class McpAgentActions(private val settings: McpSettings, private val properties: RuntimeProperties,
    private val catalog: V2CatalogService, private val jobs: V2JobStore, private val service: V2JobService,
    private val mapper: ObjectMapper) {
    companion object { const val TENANT = "chatgpt-mcp" }
    fun execute(name: String, args: JsonNode): Any = when (name) {
        "agents_catalog" -> mapOf("executions" to listOf(TaskType.STRUCTURED_GENERATION, TaskType.REPOSITORY_AGENT).associate { task ->
            task.name to catalog.executions(TENANT, task).filter { it.execution.vendorId in setOf("openai", "anthropic") && it.execution.mode == ExecutionMode.SUBSCRIPTION }
        }, "repositories" to catalog.repositoryAliases(TENANT), "defaults" to mapOf("codex" to settings.defaultCodexModel, "claude" to settings.defaultClaudeModel))
        "agents_list" -> settings.readTenants.flatMap { jobs.list(it, null, null, 100) }.filter(::visible)
            .sortedByDescending { it.view.createdAt }.take(50).map { status(it, includeResult = false) }
        "agents_status" -> status(jobs.find(id(args))?.takeIf(::visible) ?: error("Unavailable job"), includeResult = true)
        "agents_start", "agents_start_repository" -> start(args, name == "agents_start_repository")
        "agents_cancel" -> {
            val job = jobs.find(TENANT, id(args)) ?: error("Unavailable job")
            jobs.cancel(job)
            status(jobs.find(TENANT, job.view.id)!!, includeResult = false)
        }
        else -> error("Unknown action")
    }
    private fun id(args: JsonNode) = args.path("id").asText().also { require(it.matches(Regex("[0-9a-fA-F-]{36}"))) }
    private fun visible(job: StoredV2Job): Boolean = job.view.tenantId == TENANT ||
        (job.view.tenantId in settings.readTenants && job.view.jobKind == JobKind.REPOSITORY_WORK &&
            job.request.repositoryCheckout?.alias in properties.allowedRepositoryAliases(TENANT))
    private fun status(job: StoredV2Job, includeResult: Boolean): Map<String, Any?> = mapOf(
        "id" to job.view.id, "status" to job.view.status, "phase" to job.view.phase,
        "execution" to job.view.execution, "createdAt" to job.view.createdAt, "updatedAt" to job.view.updatedAt,
        "progressPercent" to job.view.progressPercent, "errorCode" to job.view.errorCode,
        "repository" to job.request.repositoryCheckout?.alias, "branch" to job.request.repositoryCheckout?.branch,
        "publication" to job.repositoryResult?.publicationStatus, "commitSha" to job.repositoryResult?.commitSha,
        "verification" to job.verificationResult?.status, "ownMcpJob" to (job.view.tenantId == TENANT),
        // Geen prompts, logregels, foutteksten of resultaten uit andere consumenten.
        "result" to job.result.takeIf { includeResult && job.view.tenantId == TENANT },
    )
    private fun start(args: JsonNode, repository: Boolean): Any {
        val requestId = args.path("requestId").asText().also { require(it.matches(Regex("[A-Za-z0-9_-]{1,120}"))) }
        val instruction = args.path("instruction").asText().also { require(it.isNotBlank() && it.length <= 16000) }
        val vendor = when (args.path("engine").asText()) { "codex" -> "openai"; "claude" -> "anthropic"; else -> error("Unknown engine") }
        val model = if (args.has("model")) args.path("model").asText().also { require(it.isNotBlank() && it.length <= 160) }
            else if (vendor == "openai") settings.defaultCodexModel else settings.defaultClaudeModel
        val task = if (repository) TaskType.REPOSITORY_AGENT else TaskType.STRUCTURED_GENERATION
        val execution = ExecutionSelection(vendor, model, ExecutionMode.SUBSCRIPTION)
        val key = "mcp-" + McpAuthorizationStore.hash(settings.owner + ":" + requestId)
        val checkout = if (repository) {
            val alias = args.path("repository").asText()
            require(alias in properties.allowedRepositoryAliases(TENANT))
            RepositoryCheckout(alias, "mcp/" + key.removePrefix("mcp-").take(24), RepositoryPublicationMode.COMMIT_AND_PUSH,
                if (args.has("baseBranch")) args.path("baseBranch").asText() else "main")
        } else null
        val schema = mapper.readTree("""{"type":"object","properties":{"summary":{"type":"string"}},"required":["summary"],"additionalProperties":false}""")
        val request = CreateJobRequest(key, if (repository) JobKind.REPOSITORY_WORK else JobKind.APPLICATION_WORK,
            task, execution, JobInput(instruction), OutputContract(schema), repositoryCheckout = checkout,
            verification = if (repository) JobVerification(VerificationMode.REPOSITORY_CONFIG) else null,
            environmentKeys = emptyList())
        // Een retry mag het bestaande resultaat ophalen wanneer de worker inmiddels offline is.
        val existing = jobs.findByIdempotency(TENANT, key)
        if (existing == null) {
            require(catalog.executions(TENANT, task).any { it.execution == execution && it.available })
            if (repository) require(catalog.repositoryAliases(TENANT).any { it.alias == checkout!!.alias && it.available })
        }
        return status(service.create(TENANT, request), includeResult = true) + mapOf("requestId" to requestId)
    }
}
