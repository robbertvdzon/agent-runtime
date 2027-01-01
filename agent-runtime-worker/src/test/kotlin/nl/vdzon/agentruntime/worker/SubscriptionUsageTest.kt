package nl.vdzon.agentruntime.worker

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import nl.vdzon.agentruntime.contracts.v2.SubscriptionLimitType
import nl.vdzon.agentruntime.contracts.v2.SubscriptionUsageObservation
import nl.vdzon.agentruntime.contracts.v2.SubscriptionUsageSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText

class SubscriptionUsageTest {
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())
    private val now = Instant.parse("2027-01-01T10:00:00Z")

    @Test fun `Claude run events contain both windows as fractions of the limit`() {
        val result = ClaudeRunUsageReader("default", mapper).read(claudeEvent(1.02, .57), now)
        assertThat(result.map { Triple(it.limitKey, it.limitType, it.usedPercent) }).containsExactly(
            Triple("five_hour", SubscriptionLimitType.FIVE_HOUR, 102.0), Triple("seven_day", SubscriptionLimitType.WEEK, 57.0),
        )
        assertThat(result.first().resetsAt).isEqualTo(Instant.ofEpochSecond(1_798_812_000))
        assertThat(result).allSatisfy { assertThat(it.planType).isNull(); assertThat(it.accountKey).isEqualTo("default"); assertThat(it.observedAt).isEqualTo(now) }
    }

    @Test fun `missing Claude percentages stay unknown and agent text cannot forge them`() {
        val reader = ClaudeRunUsageReader("default", mapper)
        assertThat(reader.read("""{"type":"rate_limit_event","rate_limit_info":{"status":"allowed","rateLimitType":"five_hour","resetsAt":1798812000}}""", now)).isEmpty()
        assertThat(reader.read("""{"type":"rate_limit_event","rate_limit_info":{"unifiedWindows":{"five_hour":{"resetsAt":1798812000},"new_window":{"utilization":0.5}}}}""", now)).isEmpty()
        val quoted = mapper.writeValueAsString(mapOf("type" to "assistant", "message" to claudeEvent(.9, .9)))
        assertThat(reader.read(quoted, now)).isEmpty()
        val warning = reader.read("""{"type":"rate_limit_event","rate_limit_info":{"status":"allowed_warning","rateLimitType":"seven_day","utilization":0.77,"resetsAt":1798812000}}""", now)
        assertThat(warning.single().usedPercent).isEqualTo(77.0)
    }

    @Test fun `Claude usage command reads structured limits without an inference prompt`(@TempDir login: Path) {
        val runner = FakeRunner(listOf(
            """{"type":"system","subtype":"init"}""",
            """{"type":"assistant","usage_report":{"session":{},"rate_limits":{"limits":[
                {"kind":"session","group":"session","percent":14,"resets_at":"2027-01-01T12:00:00+00:00"},
                {"kind":"weekly_all","group":"weekly","percent":32.5,"resets_at":null},
                {"kind":"weekly_scoped","group":"weekly","percent":8,"resets_at":"2027-01-04T12:00:00Z","scope":{"model":{"display_name":"Fable"}}}]}}}""".replace("\n", ""),
            """{"type":"result","total_cost_usd":0}"""))
        val result = ClaudeUsageCommandProbe(login, "default", mapper, runner).probe()
        assertThat(result.map { it.limitKey to it.usedPercent }).containsExactly("five_hour" to 14.0, "seven_day" to 32.5, "seven_day:fable" to 8.0)
        assertThat(result[1].resetsAt).isNull()
        assertThat(result[2].limitLabel).isEqualTo("Week · Fable")
        assertThat(runner.arguments.last()).isEqualTo("/usage")
        val withoutScope = FakeRunner(listOf("""{"type":"assistant","usage_report":{"rate_limits":null}}""", """{"type":"result"}"""))
        assertThatThrownBy { ClaudeUsageCommandProbe(login, "default", mapper, withoutScope).probe() }.isInstanceOf(SubscriptionUsageUnavailable::class.java)
    }

    @Test fun `Codex limits are classified by duration and the account ID is pseudonymous`(@TempDir root: Path) {
        val runner = FakeRunner(listOf("""{"id":1,"result":{}}""", codexAnswer()))
        val result = codexProbe(root, runner).probe()
        assertThat(result.map { Triple(it.limitKey, it.limitType, it.usedPercent) }).containsExactly(
            Triple("five_hour", SubscriptionLimitType.FIVE_HOUR, 41.0), Triple("seven_day", SubscriptionLimitType.WEEK, 3.0),
            Triple("codex-spark:seven_day", SubscriptionLimitType.MODEL_WEEK, 12.0),
        )
        assertThat(result).allSatisfy { assertThat(it.accountKey).startsWith("acct-").doesNotContain("account-uuid"); assertThat(it.planType).isEqualTo("prolite") }
        assertThat(result.map { it.accountKey }.distinct()).hasSize(1)
        assertThat(runner.input).contains("account/rateLimits/read").doesNotContain("turn/start")
        assertThat(runner.arguments.joinToString(" ")).doesNotContain("secret-token")
        assertThat(root.resolve("work").listDirectoryEntries()).isEmpty()
    }

    @Test fun `Codex without a five hour limit reports only the weekly limit`(@TempDir root: Path) {
        val result = codexProbe(root, FakeRunner(listOf(
            """{"id":2,"result":{"rateLimits":{"limitId":"codex","primary":{"usedPercent":3,"windowDurationMins":10080,"resetsAt":1799370473},"secondary":null,"planType":"prolite"}}}"""))).probe()
        assertThat(result.single().limitKey).isEqualTo("seven_day")
    }

    @Test fun `a copied Codex login that could be refreshed is never used`(@TempDir root: Path) {
        for ((expiry, refreshed) in listOf(now.minusSeconds(5) to now.minusSeconds(60), now.plusSeconds(86_400) to now.minus(Duration.ofDays(8)))) {
            val runner = FakeRunner(listOf(codexAnswer()))
            assertThatThrownBy { codexProbe(root, runner, expiry, refreshed).probe() }.isInstanceOf(SubscriptionUsageUnavailable::class.java)
            assertThat(runner.calls).isZero()
        }
        assertThatThrownBy { codexProbe(root, FakeRunner(listOf("""{"id":2,"error":{"code":-32600}}"""))).probe() }.isInstanceOf(SubscriptionUsageUnavailable::class.java)
    }

    @Test fun `delivery failures are retried in the background without touching the run`() {
        val received = CopyOnWriteArrayList<SubscriptionUsageObservation>()
        val attempts = AtomicInteger()
        val done = CountDownLatch(1)
        val monitor = monitor { batch -> if (attempts.incrementAndGet() < 3) error("server unavailable"); received += batch; done.countDown() }
        monitor.start()
        monitor.observeRun("anthropic", claudeEvent(.1, .2))
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(received.map { it.usedPercent }).contains(10.0)
    }

    @Test fun `an older server or rejected batch does not block later measurements`() {
        val calls = AtomicInteger()
        val done = CountDownLatch(1)
        val monitor = monitor { if (calls.incrementAndGet() == 1) throw RuntimeHttpException(404, "") else done.countDown() }
        monitor.start()
        monitor.observeRun("anthropic", """{"type":"rate_limit_event","rate_limit_info":{"unifiedWindows":{"five_hour":{"utilization":0.1}}}}""")
        while (calls.get() == 0) Thread.sleep(5)
        monitor.observeRun("anthropic", claudeEvent(.3, .4))
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue()
    }

    @Test fun `hanging delivery malformed output and failing probes never reach a job`() {
        val release = CountDownLatch(1)
        val failing = object : SubscriptionUsageProbe {
            override val vendorId = "openai"
            override fun probe(): List<SubscriptionUsageObservation> = error("secret-token")
        }
        val monitor = monitor(listOf(failing)) { release.await() }
        monitor.start()
        val started = System.nanoTime()
        assertThatCode {
            monitor.observeRun("anthropic", "rate_limit_event {not json")
            monitor.observeRun("unknown", claudeEvent(.1, .1))
            repeat(2_000) { monitor.observeRun("anthropic", claudeEvent(.1, .2)) }
            monitor.probeAll()
        }.doesNotThrowAnyException()
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5))
        release.countDown()
    }

    private fun monitor(probes: List<SubscriptionUsageProbe> = emptyList(), send: (List<SubscriptionUsageObservation>) -> Unit) =
        SubscriptionUsageMonitor(listOf(ClaudeRunUsageReader("default", mapper)), probes, Duration.ZERO, Duration.ofMillis(10), send)

    private fun claudeEvent(fiveHour: Double, week: Double) =
        """{"type":"rate_limit_event","rate_limit_info":{"status":"allowed","unifiedWindows":{"five_hour":{"utilization":$fiveHour,"resetsAt":1798812000},"seven_day":{"utilization":$week,"resetsAt":1799200000}}}}"""

    private fun codexAnswer() = """{"id":2,"result":{"accountId":"account-uuid","rateLimits":{},"rateLimitsByLimitId":{
        "codex":{"limitId":"codex","planType":"prolite","primary":{"usedPercent":41,"windowDurationMins":300,"resetsAt":1798812000},"secondary":{"usedPercent":3,"windowDurationMins":10080,"resetsAt":1799370473}},
        "codex-spark":{"limitId":"codex-spark","limitName":"Spark","planType":"prolite","primary":{"usedPercent":12,"windowDurationMins":10080,"resetsAt":null},"secondary":null}}}}""".replace("\n", "")

    private fun codexProbe(root: Path, runner: ProbeRunner, expiry: Instant = now.plusSeconds(86_400), refreshed: Instant = now.minusSeconds(3_600)): CodexRateLimitProbe {
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":${expiry.epochSecond}}""".toByteArray())
        root.resolve("auth.json").writeText("""{"tokens":{"access_token":"secret-token.$payload.signature"},"last_refresh":"$refreshed"}""")
        return CodexRateLimitProbe(root, false, root.resolve("work"), mapper, runner) { now }
    }

    private class FakeRunner(private val output: List<String>) : ProbeRunner {
        var calls = 0
        var arguments = emptyList<String>()
        var input = ""
        override fun run(name: String, arguments: List<String>, input: String, timeout: Duration, done: (String) -> Boolean): List<String> {
            calls++
            this.arguments = arguments
            this.input = input
            return output
        }
    }
}
