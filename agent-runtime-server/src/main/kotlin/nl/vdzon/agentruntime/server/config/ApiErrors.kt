package nl.vdzon.agentruntime.server.config

import io.micrometer.core.instrument.MeterRegistry
import nl.vdzon.agentruntime.contracts.ErrorResponse
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.slf4j.LoggerFactory
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.server.ResponseStatusException

class ApiException(val code: String, message: String, val status: HttpStatus = HttpStatus.BAD_REQUEST) : RuntimeException(message)

@RestControllerAdvice
class ApiErrors(private val metrics: MeterRegistry) {
    private val logger = LoggerFactory.getLogger(ApiErrors::class.java)

    @ExceptionHandler(ApiException::class)
    fun api(error: ApiException): ResponseEntity<ErrorResponse> {
        if (error.code.contains("ATTACHMENT") || error.code.contains("ARTIFACT") || error.code.contains("UNSAFE_FILENAME")) {
            metrics.counter("agent_runtime_file_rejections", "code", error.code).increment()
        }
        return ResponseEntity.status(error.status).body(ErrorResponse(error.code, error.message.orEmpty()))
    }

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun validation(error: MethodArgumentNotValidException) = ResponseEntity.badRequest().body(
        ErrorResponse("INVALID_REQUEST", error.bindingResult.fieldErrors.joinToString { "${it.field}: ${it.defaultMessage}" })
    )

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable(error: HttpMessageNotReadableException): ResponseEntity<ErrorResponse> = ResponseEntity.badRequest()
        .body(ErrorResponse("INVALID_REQUEST", "The request body is incomplete or invalid."))

    @ExceptionHandler(ResponseStatusException::class)
    fun responseStatus(error: ResponseStatusException) = ResponseEntity.status(error.statusCode)
        .body(ErrorResponse("AUTHENTICATION_FAILED", error.reason ?: "Authentication failed."))

    /** Een onbekende route, zoals de verwijderde v1-API, is een clientfout en geen serverstoring. */
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException::class, org.springframework.web.HttpRequestMethodNotSupportedException::class)
    fun notFound(error: Exception): ResponseEntity<ErrorResponse> = ResponseEntity.status(HttpStatus.NOT_FOUND)
        .body(ErrorResponse("NOT_FOUND", "Not found."))

    @ExceptionHandler(Exception::class)
    fun unexpected(error: Exception): ResponseEntity<ErrorResponse> {
        logger.error("Unexpected request failure", error)
        return ResponseEntity.internalServerError()
            .body(ErrorResponse("INTERNAL_ERROR", "The request could not be processed safely."))
    }
}
