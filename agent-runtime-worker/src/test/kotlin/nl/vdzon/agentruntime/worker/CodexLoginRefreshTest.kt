package nl.vdzon.agentruntime.worker

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

class CodexLoginRefreshTest {
    private val now = Instant.parse("2027-01-10T12:00:00Z")
    @TempDir lateinit var root: Path
    private val source get() = root.resolve("codex").createDirectories()
    private val auth get() = source.resolve("auth.json")

    private fun login(age: Duration, token: String, account: String = "a") =
        """{"tokens":{"access_token":"$token","refresh_token":"r-$token","account_id":"$account"},"last_refresh":"${now.minus(age)}"}"""

    private fun refresh(codex: (Path) -> Unit): Boolean = CodexLoginRefresh(source, root.resolve("work"), jacksonObjectMapper(), object : ProbeRunner {
        override fun run(name: String, arguments: List<String>, input: String, timeout: Duration, done: (String) -> Boolean): List<String> {
            assertThat(input).contains("\"refreshToken\":true")
            val mounted = Path.of(arguments[1].removeSuffix(":/login"))
            assertThat(mounted).isNotEqualTo(source)
            codex(mounted.resolve("auth.json"))
            return emptyList()
        }
    }) { now }.refreshIfDue()

    private fun assertNothingLeftBehind() {
        assertThat(source.listDirectoryEntries()).containsExactly(auth)
        assertThat(root.resolve("work").listDirectoryEntries()).isEmpty()
    }

    @Test fun `a recent login is left alone`() {
        auth.writeText(login(Duration.ofDays(4), "old"))
        assertThat(refresh { error("must not run") }).isFalse()
    }

    @Test fun `a due login is replaced by the renewed one with owner only access`() {
        auth.writeText(login(Duration.ofDays(5), "old"))
        assertThat(refresh { it.writeText(login(Duration.ZERO, "new")) }).isTrue()
        assertThat(auth.readText()).isEqualTo(login(Duration.ZERO, "new"))
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(auth))).isEqualTo("rw-------")
        assertNothingLeftBehind()
    }

    @Test fun `a login renewed just before a timeout is not lost`() {
        auth.writeText(login(Duration.ofDays(6), "old"))
        assertThat(refresh { it.writeText(login(Duration.ZERO, "new")); throw SubscriptionUsageUnavailable("timeout") }).isTrue()
        assertThat(auth.readText()).contains("new")
    }

    @Test fun `failed partial or foreign results never replace the login`() {
        val original = login(Duration.ofDays(6), "old")
        auth.writeText(original)
        val results = listOf<(Path) -> Unit>({ }, { it.writeText("{") }, { it.writeText(login(Duration.ZERO, "")) }, { it.writeText(login(Duration.ZERO, "new", "b")) }, { error("docker") })
        for (result in results) {
            assertThatThrownBy { refresh(result) }.isInstanceOf(SubscriptionUsageUnavailable::class.java)
            assertThat(auth.readText()).isEqualTo(original)
            assertNothingLeftBehind()
        }
    }

    @Test fun `a login made during the refresh wins`() {
        auth.writeText(login(Duration.ofDays(6), "old"))
        assertThat(refresh { it.writeText(login(Duration.ZERO, "new")); auth.writeText(login(Duration.ZERO, "manual")) }).isFalse()
        assertThat(auth.readText()).contains("manual")
        assertNothingLeftBehind()
    }
}
