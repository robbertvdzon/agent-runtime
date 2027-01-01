package nl.vdzon.agentruntime.worker

import com.fasterxml.jackson.databind.ObjectMapper
import nl.vdzon.agentruntime.contracts.v2.SubscriptionUsageObservation
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Reads percentages a provider already includes in the output of a regular execution. */
internal interface RunSubscriptionUsageReader {
    val vendorId: String
    fun read(line: String, observedAt: Instant): List<SubscriptionUsageObservation>
}

/** Actively reads account limits without starting a model call. */
internal interface SubscriptionUsageProbe {
    val vendorId: String
    fun probe(): List<SubscriptionUsageObservation>
}

/** An expected reason for a missing measurement; the message never contains provider output. */
internal class SubscriptionUsageUnavailable(message: String) : RuntimeException(message)

/**
 * Collects subscription percentages next to regular work. Job threads only parse a rare event and
 * offer it to a bounded queue; delivery and probes run on daemon threads and never throw to a job.
 */
internal class SubscriptionUsageMonitor(
    readers: List<RunSubscriptionUsageReader>,
    private val probes: List<SubscriptionUsageProbe>,
    private val interval: Duration,
    private val retryDelay: Duration = Duration.ofSeconds(10),
    private val send: (List<SubscriptionUsageObservation>) -> Unit,
) {
    private val readers = readers.associateBy { it.vendorId }
    private val queue = ArrayBlockingQueue<SubscriptionUsageObservation>(500)
    private val lastProblem = mutableMapOf<String, String>()

    fun observeRun(vendorId: String, line: String) {
        runCatching { readers[vendorId]?.read(line, Instant.now())?.forEach(::enqueue) }
    }

    fun start() {
        Thread(::deliver, "subscription-usage-delivery").apply { isDaemon = true; start() }
        if (probes.isEmpty() || interval.isZero) return
        Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "subscription-usage-probe").apply { isDaemon = true } }
            .scheduleWithFixedDelay(::probeAll, minOf(20L, interval.seconds), interval.seconds, TimeUnit.SECONDS)
    }

    internal fun probeAll() = probes.forEach { probe ->
        val problem = try {
            probe.probe().forEach(::enqueue)
            null
        } catch (error: SubscriptionUsageUnavailable) {
            error.message.orEmpty()
        } catch (error: Exception) {
            error.javaClass.simpleName
        }
        // Report a change only once instead of every interval.
        if (problem != lastProblem[probe.vendorId].orEmpty().ifEmpty { null }) {
            if (problem != null) System.err.println("Subscription usage of ${probe.vendorId} is unavailable: $problem")
            lastProblem[probe.vendorId] = problem.orEmpty()
        }
    }

    private fun enqueue(observation: SubscriptionUsageObservation) {
        // With an unreachable server the newest readings are the useful ones.
        while (!queue.offer(observation)) queue.poll()
    }

    private fun deliver() {
        try {
            while (true) {
                val batch = mutableListOf(queue.take())
                queue.drainTo(batch, 49)
                while (!delivered(batch)) Thread.sleep(retryDelay.toMillis())
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun delivered(batch: List<SubscriptionUsageObservation>): Boolean = try {
        send(batch)
        true
    } catch (error: InterruptedException) {
        throw error
    } catch (error: RuntimeHttpException) {
        // A rejected batch, or a server without this route, will not improve by retrying.
        error.status in 400..499 && error.status != 429
    } catch (_: Exception) {
        false
    }

    companion object {
        fun create(config: WorkerConfig, mapper: ObjectMapper, send: (List<SubscriptionUsageObservation>) -> Unit): SubscriptionUsageMonitor {
            val runner = DockerProbeRunner(config.executionImage)
            val probes = buildList {
                val codexSource = config.codexUsageLoginDir ?: config.codexCredentials
                if (codexSource != null) add(CodexRateLimitProbe(codexSource, config.codexUsageLoginDir != null, config.workRoot, mapper, runner))
                config.claudeUsageLoginDir?.let { add(ClaudeUsageCommandProbe(it, config.claudeAccountAlias, mapper, runner)) }
            }
            return SubscriptionUsageMonitor(listOf(ClaudeRunUsageReader(config.claudeAccountAlias, mapper)), probes, config.subscriptionUsageInterval, send = send)
        }
    }
}

/** Runs one short-lived CLI container and hands over its stdout lines until [done] is satisfied. */
internal interface ProbeRunner {
    fun run(name: String, arguments: List<String>, input: String, timeout: Duration, done: (String) -> Boolean): List<String>
}

internal class DockerProbeRunner(private val image: String) : ProbeRunner {
    override fun run(name: String, arguments: List<String>, input: String, timeout: Duration, done: (String) -> Boolean): List<String> {
        val container = "ar-usage-$name-${java.util.UUID.randomUUID().toString().take(8)}"
        val (options, command) = arguments.takeWhile { it != IMAGE } to arguments.dropWhile { it != IMAGE }.drop(1)
        val process = ProcessBuilder(
            listOf("docker", "run", "--rm", "-i", "--pull", "missing", "--name", container, "--memory", "1g", "--cpus", "1", "--pids-limit", "256") +
                options + image + command,
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val finished = java.util.concurrent.CountDownLatch(1)
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { all ->
                    all.takeWhile { line -> lines += line; !(lines.size >= 1_000 || done(line)) }.forEach { }
                }
            } catch (_: Exception) {
                // The process was stopped; the caller judges the collected lines.
            } finally {
                finished.countDown()
            }
        }.apply { isDaemon = true; this.name = "subscription-usage-output"; start() }
        try {
            // Keep stdin open: the Codex app-server stops as soon as its input is closed.
            runCatching { process.outputStream.apply { write(input.toByteArray()); flush() } }
            if (!finished.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) throw SubscriptionUsageUnavailable("the local provider CLI did not answer in time")
            return lines.toList()
        } finally {
            runCatching { process.outputStream.close() }
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                runCatching {
                    ProcessBuilder("docker", "rm", "-f", container).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(15, TimeUnit.SECONDS)
                }
            }
        }
    }

    companion object {
        /** Placeholder separating docker options from the command inside the image. */
        const val IMAGE = "{image}"
    }
}
