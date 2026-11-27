package nl.vdzon.agentruntime.server.monitor

import jakarta.servlet.http.HttpServletRequest
import nl.vdzon.agentruntime.contracts.v2.CostValue
import nl.vdzon.agentruntime.server.config.ApiException
import nl.vdzon.agentruntime.server.config.ApiSecurity
import nl.vdzon.agentruntime.server.config.PrincipalRole
import nl.vdzon.agentruntime.server.config.RuntimeEnvironment
import nl.vdzon.agentruntime.server.config.RuntimeProperties
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class ManagementList<T>(
    val serverTime: Instant, val items: List<T>, val nextCursor: String? = null,
    val previousCursor: String? = null, val consumers: List<String> = emptyList(),
)
data class ManagementEnvironment(val serverTime: Instant, val environment: String, val version: String = "0.1.0")
data class ManagementModelUsage(
    val apiVersion: String, val vendorId: String, val model: String, val mode: String?, val jobCount: Long,
)
data class ManagementConsumerItem(
    val consumer: String, val totalJobs: Long, val jobsLast24Hours: Long, val jobsLast7Days: Long,
    val jobsLast30Days: Long, val jobsInPeriod: Long, val costsInPeriod: List<CostValue>,
    val legacyJobsInPeriod: Long, val models: List<ManagementModelUsage>,
)
data class ManagementConsumerOverview(
    val serverTime: Instant, val from: Instant, val until: Instant, val items: List<ManagementConsumerItem>,
)

/**
 * De beheerinterface vraagt hier bij het laden de omgevingsnaam op. Het pad draagt nog het
 * voorvoegsel van de verwijderde v1-API; alle overige beheerroutes staan onder `/v2/management`.
 */
@RestController
@RequestMapping("/v1/management")
class AdminController(private val properties: RuntimeProperties) {
    @GetMapping("/environment")
    fun environment(request: HttpServletRequest): ManagementEnvironment {
        if (ApiSecurity.identity(request).role != PrincipalRole.ADMIN) throw ApiException("FORBIDDEN", "Administrator required.", HttpStatus.FORBIDDEN)
        return ManagementEnvironment(Instant.now(), if (properties.environment == RuntimeEnvironment.PRODUCTION) "Productie" else "Acceptatie")
    }
}

@RestController
class HealthController {
    @GetMapping("/healthz") fun health() = mapOf("status" to "UP")
}
