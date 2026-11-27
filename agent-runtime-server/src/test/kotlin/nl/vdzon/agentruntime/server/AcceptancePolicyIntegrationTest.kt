package nl.vdzon.agentruntime.server

import com.fasterxml.jackson.databind.ObjectMapper
import nl.vdzon.agentruntime.contracts.v2.CreateJobRequest
import nl.vdzon.agentruntime.contracts.v2.ExecutorCapability
import nl.vdzon.agentruntime.contracts.v2.WorkerRegistrationRequest
import nl.vdzon.agentruntime.contracts.v2.ExecutionMode
import nl.vdzon.agentruntime.contracts.v2.ExecutionSelection
import nl.vdzon.agentruntime.contracts.v2.JobInput
import nl.vdzon.agentruntime.contracts.v2.JobKind
import nl.vdzon.agentruntime.contracts.v2.OutputContract
import nl.vdzon.agentruntime.contracts.v2.TaskType
import nl.vdzon.agentruntime.contracts.v2.CreateMockFixtureRequest
import nl.vdzon.agentruntime.server.config.RuntimeEnvironment
import nl.vdzon.agentruntime.server.config.RuntimeProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

@SpringBootTest(properties = [
    "agent-runtime.environment=ACCEPTANCE",
    "agent-runtime.worker-api-enabled=false",
    "agent-runtime.product-factory-providers=MOCKED",
    "agent-runtime.software-factory-providers=MOCKED",
    "agent-runtime.hkh-autopilot-providers=MOCKED",
    "agent-runtime.hkh-providers=MOCKED",
    "agent-runtime.pvdd-providers=MOCKED",
    "agent-runtime.pvdd-models=mock-model,mock",
    "agent-runtime.personal-news-feed-providers=MOCKED",
    "agent-runtime.test-control-token=acceptance-test-control-token-123456",
    "spring.datasource.url=jdbc:h2:mem:agent_runtime_acceptance_policy;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
])
@AutoConfigureMockMvc
class AcceptancePolicyIntegrationTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val mapper: ObjectMapper,
) {
    @Test
    fun `acceptance only accepts mocked jobs`() {
        listOf(PRODUCT_TOKEN, HKH_AUTOPILOT_TOKEN, HKH_TOKEN, PVDD_TOKEN).forEach { token ->
            mvc.perform(
                post("/v2/jobs").bearer(token).contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(mockRequest()))
            ).andExpect(status().isAccepted)
        }

        listOf(ExecutionSelection("openai", "gpt-5.6-sol", ExecutionMode.SUBSCRIPTION), ExecutionSelection("anthropic", "claude-opus-4-8", ExecutionMode.SUBSCRIPTION)).forEach { execution ->
            val response = mvc.perform(
                post("/v2/jobs").bearer(PRODUCT_TOKEN).contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(mockRequest().copy(execution = execution)))
            ).andExpect(status().is4xxClientError).andReturn().response
            assertThat(mapper.readTree(response.contentAsString).path("code").asText()).isEqualTo("EXECUTION_NOT_ALLOWED")
        }
    }

    @Test
    fun `acceptance does not expose the worker api`() {
        val registration = WorkerRegistrationRequest(
            workerId = "acceptance-worker",
            bootId = UUID.randomUUID().toString(),
            executors = setOf(ExecutorCapability("openai", "gpt-5.6-sol", ExecutionMode.SUBSCRIPTION, setOf(TaskType.STRUCTURED_GENERATION))),
        )
        val response = mvc.perform(
            post("/v2/workers/register").bearer(WORKER_TOKEN).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(registration))
        ).andExpect(status().isNotFound).andReturn().response
        assertThat(mapper.readTree(response.contentAsString).path("code").asText()).isEqualTo("NOT_FOUND")
    }

    @Test
    fun `acceptance test control has a separate least privilege credential`() {
        val fixture=CreateMockFixtureRequest("product-factory",UUID.randomUUID().toString(),result=mapper.readTree("""{"text":"ok"}"""))
        mvc.perform(post("/v2/test-control/mocks").bearer(PRODUCT_TOKEN).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(fixture))).andExpect(status().isForbidden)
        mvc.perform(post("/v2/test-control/mocks").bearer(TEST_CONTROL_TOKEN).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(fixture))).andExpect(status().isOk)
        mvc.perform(post("/v2/jobs").bearer(TEST_CONTROL_TOKEN).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(mockRequest()))).andExpect(status().isForbidden)
    }

    @Test
    fun `acceptance configuration cannot widen the execution boundary`() {
        assertThatThrownBy {
            RuntimeProperties(
                environment = RuntimeEnvironment.ACCEPTANCE,
                workerApiEnabled = true,
                productFactoryProviders = "MOCKED",
                softwareFactoryProviders = "MOCKED",
                hkhAutopilotProviders = "MOCKED",
                hkhProviders = "MOCKED",
                pvddProviders = "MOCKED",
                pvddModels = "mock-model,mock",
            ).validate()
        }.hasMessage("Acceptance must have the worker API disabled.")

        assertThatThrownBy {
            RuntimeProperties(
                environment = RuntimeEnvironment.ACCEPTANCE,
                workerApiEnabled = false,
                productFactoryProviders = "MOCKED,CODEX",
                softwareFactoryProviders = "MOCKED",
                hkhAutopilotProviders = "MOCKED",
                hkhProviders = "MOCKED",
                pvddProviders = "MOCKED",
                pvddModels = "mock-model,mock",
            ).validate()
        }.hasMessage("Acceptance Product Factory may only allow MOCKED.")

        assertThatThrownBy {
            RuntimeProperties(
                environment = RuntimeEnvironment.ACCEPTANCE,
                workerApiEnabled = false,
                productFactoryProviders = "MOCKED",
                softwareFactoryProviders = "MOCKED",
                hkhAutopilotProviders = "MOCKED,CODEX",
                hkhProviders = "MOCKED",
                pvddProviders = "MOCKED",
                pvddModels = "mock-model,mock",
            ).validate()
        }.hasMessage("Acceptance HKH Autopilot may only allow MOCKED.")
    }

    private fun mockRequest() = CreateJobRequest(
        idempotencyKey = UUID.randomUUID().toString(),
        jobKind = JobKind.APPLICATION_WORK,
        taskType = TaskType.STRUCTURED_GENERATION,
        execution = ExecutionSelection("mock", "mock", ExecutionMode.MOCK),
        input = JobInput("Return the required JSON."),
        output = OutputContract(mapper.readTree("""{"type":"object"}""")),
    )

    private fun org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder.bearer(token: String) =
        header("Authorization", "Bearer $token")

    companion object {
        const val PRODUCT_TOKEN = "local-product-factory-token"
        const val HKH_AUTOPILOT_TOKEN = "local-hkh-autopilot-token"
        const val HKH_TOKEN = "local-hkh-token"
        const val PVDD_TOKEN = "local-pvdd-token"
        const val WORKER_TOKEN = "local-worker-token"
        const val TEST_CONTROL_TOKEN = "acceptance-test-control-token-123456"
    }
}
