package nl.vdzon.agentruntime.server.mcp

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import nl.vdzon.agentruntime.contracts.v2.*
import nl.vdzon.agentruntime.server.config.RuntimeProperties
import nl.vdzon.agentruntime.server.v2.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import java.time.Instant

class McpAgentActionsTest {
    private val mapper = jacksonObjectMapper().findAndRegisterModules()
    private val settings = mock(McpSettings::class.java).also {
        `when`(it.owner).thenReturn("owner@test.example")
        `when`(it.readTenants).thenReturn(setOf("software-factory", "chatgpt-mcp"))
        `when`(it.defaultCodexModel).thenReturn("test-codex")
        `when`(it.defaultClaudeModel).thenReturn("test-claude")
    }
    private val properties = RuntimeProperties(mcpRepositoryAliases = "hkh")
    private val catalog = mock(V2CatalogService::class.java)
    private val jobs = mock(V2JobStore::class.java)
    private var submitted: CreateJobRequest? = null
    private val service = mock(V2JobService::class.java, org.mockito.stubbing.Answer { call ->
        assertEquals("chatgpt-mcp", call.getArgument<String>(0))
        val request = call.getArgument<CreateJobRequest>(1)
        submitted = request
        job("chatgpt-mcp", request)
    })
    private val actions = McpAgentActions(settings, properties, catalog, jobs, service, mapper)
    private fun request(repository: String? = null) = CreateJobRequest("key", if(repository == null) JobKind.APPLICATION_WORK else JobKind.REPOSITORY_WORK,
        if(repository == null) TaskType.STRUCTURED_GENERATION else TaskType.REPOSITORY_AGENT,
        ExecutionSelection("openai", "test-codex", ExecutionMode.SUBSCRIPTION), JobInput("private instruction"), OutputContract(mapper.readTree("{}")),
        repositoryCheckout = repository?.let { RepositoryCheckout(it, "story/123", RepositoryPublicationMode.COMMIT_AND_PUSH) })
    private fun job(tenant: String, request: CreateJobRequest) = StoredV2Job(JobView("00000000-0000-0000-0000-000000000001", tenant, request.idempotencyKey,
        request.jobKind, request.taskType, request.execution, JobStatus.SUCCEEDED, "DONE", 1, 3, 100, "private progress", "ERROR_CODE", "private error", Instant.now(), Instant.now(), Instant.now()),
        request, mapper.readTree("{\"summary\":\"private result\"}"), null, null, false)
    @Test fun `foreign application work and non allowed repositories stay hidden`() {
        val privateJob = job("robberts-assistent", request())
        val foreignApp = job("software-factory", request())
        val foreignCode = job("software-factory", request("hkh"))
        val forbiddenCode = job("software-factory", request("other"))
        `when`(jobs.list("software-factory", null, null, 100)).thenReturn(listOf(foreignApp, foreignCode, forbiddenCode))
        `when`(jobs.list("chatgpt-mcp", null, null, 100)).thenReturn(emptyList())
        val result = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(actions.execute("agents_list", mapper.createObjectNode()))
        assertEquals(1, result.size())
        assertFalse(result.toString().contains("private"))
        assertEquals("hkh", result[0].path("repository").asText())
        `when`(jobs.find(privateJob.view.id)).thenReturn(privateJob)
        assertThrows(IllegalStateException::class.java) { actions.execute("agents_status", mapper.readTree("{\"id\":\"${privateJob.view.id}\"}")) }
        assertThrows(IllegalStateException::class.java) { actions.execute("agents_cancel", mapper.readTree("{\"id\":\"${privateJob.view.id}\"}")) }
    }
    @Test fun `repository start fixes tenant branch credential policy and verification`() {
        val execution = ExecutionSelection("openai", "test-codex", ExecutionMode.SUBSCRIPTION)
        `when`(catalog.executions("chatgpt-mcp", TaskType.REPOSITORY_AGENT)).thenReturn(listOf(ExecutionOptionView(execution, setOf(TaskType.REPOSITORY_AGENT), true, 1, Instant.now())))
        `when`(catalog.repositoryAliases("chatgpt-mcp")).thenReturn(listOf(RepositoryAliasOptionView("hkh", true, 1, Instant.now())))
        val args = mapper.readTree("""{"engine":"codex","instruction":"Implement story","requestId":"story-123","repository":"hkh"}""")
        actions.execute("agents_start_repository", args)
        val request = submitted!!
        assertTrue(request.environmentKeys.isEmpty())
        assertEquals(VerificationMode.REPOSITORY_CONFIG, request.verification!!.mode)
        assertTrue(request.repositoryCheckout!!.branch.matches(Regex("mcp/[a-f0-9]{24}")))
        assertEquals("main", request.repositoryCheckout!!.createFromBranch)
        assertNull(request.repositorySnapshot)
        assertEquals(ExecutionMode.SUBSCRIPTION, request.execution.mode)
        `when`(jobs.findByIdempotency("chatgpt-mcp", request.idempotencyKey)).thenReturn(job("chatgpt-mcp", request))
        `when`(catalog.executions("chatgpt-mcp", TaskType.REPOSITORY_AGENT)).thenReturn(emptyList())
        actions.execute("agents_start_repository", args)
        assertEquals(request, submitted)
        assertThrows(IllegalArgumentException::class.java) { actions.execute("agents_start_repository", args.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().put("repository", "other")) }
    }
}
