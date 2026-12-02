package nl.vdzon.agentruntime.server.mcp

import jakarta.servlet.http.HttpServletRequest
import nl.vdzon.agentruntime.server.config.ApiSecurity
import nl.vdzon.agentruntime.server.config.PrincipalRole
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

/** Alleen bestaande management-authenticatie; een MCP-token wordt door ApiSecurity geweigerd. */
@RestController
@ConditionalOnProperty(name = ["AR_MCP_ENABLED"], havingValue = "true")
class McpConnectionsController(private val settings: McpSettings, private val authorizations: McpAuthorizationStore) {
    private fun admin(request: HttpServletRequest) {
        if (ApiSecurity.identity(request).role != PrincipalRole.ADMIN) throw ResponseStatusException(HttpStatus.FORBIDDEN)
    }
    @GetMapping("/v2/management/mcp/connections")
    fun list(request: HttpServletRequest): ResponseEntity<Any> {
        admin(request)
        try {
            val result = authorizations.connections(settings.owner).filter { it.accessToken?.isActive == true || it.refreshToken?.isActive == true }
                .map { mapOf("id" to it.id, "scopes" to it.authorizedScopes, "expiresAt" to it.getAttribute<Any>("mcpExpiresAt"), "client" to "ChatGPT") }
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(mapOf("connections" to result))
        } finally { authorizations.clearRequest() }
    }
    @DeleteMapping("/v2/management/mcp/connections/{id}")
    fun revoke(request: HttpServletRequest, @PathVariable id: String): ResponseEntity<Any> {
        admin(request)
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        try {
            val grant = authorizations.findById(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
            if (grant.principalName != settings.owner) throw ResponseStatusException(HttpStatus.NOT_FOUND)
            authorizations.remove(grant)
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(mapOf("revoked" to true))
        } finally { authorizations.clearRequest() }
    }
}
