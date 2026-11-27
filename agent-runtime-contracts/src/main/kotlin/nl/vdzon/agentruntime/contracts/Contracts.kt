package nl.vdzon.agentruntime.contracts

import java.time.Instant

/** De abonnementsproviders waarvoor een worker lokale credentials en geadverteerde modellen kan hebben. */
enum class Provider { CODEX, CLAUDE, MOCKED }

data class JsonValidationError(
    val path: String,
    val keyword: String,
    val message: String,
)

data class ErrorResponse(val code: String, val message: String, val timestamp: Instant = Instant.now())
