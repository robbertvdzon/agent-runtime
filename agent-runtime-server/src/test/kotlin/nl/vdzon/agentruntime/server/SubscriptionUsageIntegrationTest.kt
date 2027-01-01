package nl.vdzon.agentruntime.server

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@SpringBootTest(properties = ["agent-runtime.environment=LOCAL", "spring.datasource.url=jdbc:h2:mem:subscription-usage;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"])
@AutoConfigureMockMvc
class SubscriptionUsageIntegrationTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val mapper: ObjectMapper,
) {
    private val minute = Instant.now().truncatedTo(ChronoUnit.MINUTES).minusSeconds(60)

    @BeforeEach fun prepare() {
        jdbc.update("DELETE FROM runtime_v2_subscription_usage")
        jdbc.update("DELETE FROM runtime_v2_worker")
        register("mac", "anthropic", "mistral")
        register("linux", "anthropic", "openai")
    }

    @Test fun `readings of one account from several workers are never added up`() {
        send("mac", observation(14.0, minute.minusSeconds(300)))
        send("linux", observation(15.0, minute))
        val account = load().path("accounts").single()
        assertThat(account.path("planLabel").asText()).isEqualTo("Claude Max 5x")
        assertThat(account.path("planSource").asText()).isEqualTo("CONFIGURED")
        val limit = account.path("limits").single()
        assertThat(limit.path("usedPercent").asDouble()).isEqualTo(15.0)
        assertThat(limit.path("series").map { it.path("usedPercent").asDouble() }).containsExactly(14.0, 15.0)
        assertThat(limit.path("windows").single().path("peakPercent").asDouble()).isEqualTo(15.0)
        assertThat(load().path("unmeasuredVendors").map { it.asText() }).containsExactly("mistral", "openai")
        assertThat(account.path("simulation").path("factor").asDouble()).isEqualTo(5.0)
        assertThat(account.path("simulation").path("official").asBoolean()).isTrue()
    }

    @Test fun `replays and concurrent readings within a minute keep one row with the highest value`() {
        repeat(2) { send("mac", observation(20.0, minute)) }
        send("linux", observation(19.0, minute.plusSeconds(10)))
        send("linux", observation(21.5, minute.plusSeconds(20)))
        assertThat(rows()).isEqualTo(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            pool.invokeAll((1..16).map { Callable { send(if (it % 2 == 0) "mac" else "linux", observation(it.toDouble(), minute.minusSeconds(600))) } }).forEach { it.get() }
        } finally { pool.shutdown() }
        assertThat(rows()).isEqualTo(2)
        assertThat(load().path("accounts").single().path("limits").single().path("series").map { it.path("usedPercent").asDouble() }).containsExactly(16.0, 21.5)
    }

    @Test fun `resets start a new window while shifting reset times do not`() {
        val reset = minute.minus(30, ChronoUnit.MINUTES)
        send("mac", observation(0.0, reset.minusSeconds(7_200), reset.minusSeconds(3_000)))
        send("mac", observation(60.0, reset.minusSeconds(6_000), reset.minusSeconds(60))) // unused window moved forward
        send("mac", observation(95.0, reset.minusSeconds(600), reset))
        send("mac", observation(4.0, minute, minute.plusSeconds(16_200)))
        val limit = load().path("accounts").single().path("limits").single()
        assertThat(limit.path("series").map { it.path("window").asInt() }).containsExactly(0, 0, 0, 1)
        assertThat(limit.path("windows").map { it.path("peakPercent").asDouble() }).containsExactly(95.0, 4.0)
    }

    @Test fun `a percentage from before an unobserved reset is unknown instead of zero`() {
        send("mac", observation(80.0, minute.minusSeconds(7_200), minute.minusSeconds(3_600)))
        val limit = load().path("accounts").single().path("limits").single()
        assertThat(limit.has("usedPercent")).isFalse()
        assertThat(limit.path("windows").single().path("peakPercent").asDouble()).isEqualTo(80.0)
        assertThat(limit.path("lastObservedAt").asText()).isNotBlank()
    }

    @Test fun `long ranges show actual peaks and separate plans`() {
        // Written directly, since the API refuses back-dated measurements.
        val start = Instant.now().minus(Duration.ofDays(20)).truncatedTo(ChronoUnit.HOURS)
        for (index in 0 until 36) insert("prolite", index.toDouble(), start.plusSeconds(index * 300L), start.plus(Duration.ofDays(7)))
        insert("plus", 50.0, Instant.now().minusSeconds(600), Instant.now().plusSeconds(86_400))
        val account = load(2160).path("accounts").single()
        assertThat(account.path("planType").asText()).isEqualTo("plus")
        assertThat(account.has("simulation")).isFalse()
        val limit = account.path("limits").single()
        assertThat(limit.path("series").size()).isLessThan(5)
        assertThat(limit.path("series").map { it.path("usedPercent").asDouble() }).contains(35.0, 50.0)
        assertThat(limit.path("windows").map { it.path("peakPercent").asDouble() }).containsExactly(50.0)
        assertThat(load(24).path("accounts").single().path("limits").single().path("series")).hasSize(1)
    }

    @Test fun `access and input are restricted and rejected batches store nothing`() {
        val valid = observation(10.0, minute)
        for (invalid in listOf(valid + ("usedPercent" to -1), valid + ("accountKey" to "person@example.com"), valid + ("observedAt" to Instant.now().plusSeconds(600).toString()),
            valid + ("observedAt" to Instant.now().minus(Duration.ofDays(2)).toString()), valid + ("vendorId" to "Not A Vendor"))) {
            mvc.perform(request("mac", "boot-mac", valid, invalid)).andExpect(status().isBadRequest)
        }
        mvc.perform(request("mac", "another-boot", valid)).andExpect(status().isConflict)
        mvc.perform(request("mac", "boot-mac")).andExpect(status().isBadRequest)
        mvc.perform(request("mac", "boot-mac", valid, token = "local-hkh-token")).andExpect(status().isForbidden)
        mvc.perform(get(PATH).header("Authorization", "Bearer local-hkh-token")).andExpect(status().isForbidden)
        mvc.perform(get(PATH).header("Authorization", "Bearer local-admin-token").param("hours", "25")).andExpect(status().isBadRequest)
        assertThat(rows()).isZero()
        assertThat(load().path("accounts")).isEmpty()
    }

    private fun observation(percent: Double, at: Instant, reset: Instant = minute.plusSeconds(7_200)) = mapOf(
        "vendorId" to "anthropic", "accountKey" to "default", "limitKey" to "five_hour", "limitType" to "FIVE_HOUR", "windowMinutes" to 300,
        "usedPercent" to percent, "observedAt" to at.toString(), "resetsAt" to reset.toString(), "source" to "CLAUDE_RATE_LIMIT_EVENT",
    )

    private fun request(worker: String, boot: String, vararg observations: Map<String, Any>, token: String = "local-worker-token") =
        post("/v2/workers/$worker/subscription-usage").header("Authorization", "Bearer $token").contentType("application/json")
            .content(mapper.writeValueAsString(mapOf("bootId" to boot, "observations" to observations.toList())))

    private fun send(worker: String, observation: Map<String, Any>) { mvc.perform(request(worker, "boot-$worker", observation)).andExpect(status().isNoContent) }

    private fun load(hours: Int = 24): JsonNode = mapper.readTree(mvc.perform(get(PATH).header("Authorization", "Bearer local-admin-token").param("hours", hours.toString()))
        .andExpect(status().isOk).andReturn().response.contentAsString)

    private fun register(worker: String, vararg vendors: String) {
        val executors = vendors.map { mapOf("vendorId" to it, "model" to "model", "mode" to "SUBSCRIPTION", "taskTypes" to listOf("STRUCTURED_GENERATION")) }
        mvc.perform(post("/v2/workers/register").header("Authorization", "Bearer local-worker-token").contentType("application/json")
            .content(mapper.writeValueAsString(mapOf("workerId" to worker, "bootId" to "boot-$worker", "executors" to executors, "availableEnvironmentKeys" to emptyList<String>(),
                "availableRepositoryAliases" to emptyList<String>(), "maxConcurrency" to 2, "versions" to emptyMap<String, String>())))).andExpect(status().isOk)
    }

    private fun insert(plan: String, percent: Double, at: Instant, reset: Instant) {
        jdbc.update("""INSERT INTO runtime_v2_subscription_usage
            (vendor_id,account_key,plan_type,plan_source,limit_key,limit_type,window_minutes,used_percent,resets_at,observed_at,observed_minute,source,worker_id,created_at)
            VALUES ('openai','acct-test',?,'MEASURED','seven_day','WEEK',10080,?,?,?,?,'CODEX_ACCOUNT_RATE_LIMITS','mac',CURRENT_TIMESTAMP)""",
            plan, percent.toBigDecimal(), reset.atOffset(java.time.ZoneOffset.UTC), at.atOffset(java.time.ZoneOffset.UTC), at.epochSecond / 60)
    }

    private fun rows() = jdbc.queryForObject("SELECT COUNT(*) FROM runtime_v2_subscription_usage", Int::class.java)!!

    private companion object { const val PATH = "/v2/management/usage/subscriptions" }
}
