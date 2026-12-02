package nl.vdzon.agentruntime.server.mcp

import nl.vdzon.agentruntime.server.config.RuntimeProperties
import nl.vdzon.agentruntime.server.config.RuntimeEnvironment
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.net.URI
import java.util.Base64

@Component
@ConditionalOnProperty(name = ["AR_MCP_ENABLED"], havingValue = "true")
class McpSettings(env: Environment, properties: RuntimeProperties) {
    val base = env.getRequiredProperty("AR_MCP_PUBLIC_URL").trimEnd('/')
    val resource = "$base/mcp"
    val owner = env.getRequiredProperty("AR_MCP_OWNER").lowercase()
    val clientId = "agent-runtime-chatgpt"
    val clientSecretHash = env.getRequiredProperty("AR_MCP_CLIENT_SECRET_HASH")
    val callback = env.getRequiredProperty("AR_MCP_CALLBACK_URL")
    val storageKey = Base64.getDecoder().decode(env.getRequiredProperty("AR_MCP_STORAGE_KEY"))
    val scopes = setOf("agents:read", "agents:run", "agents:cancel")
    val defaultCodexModel = env.getRequiredProperty("AR_MCP_CODEX_MODEL")
    val defaultClaudeModel = env.getRequiredProperty("AR_MCP_CLAUDE_MODEL")
    val readTenants = setOf("software-factory", "chatgpt-mcp")
    init {
        val uri = URI(base)
        require(uri.scheme == "https" && uri.host != null && uri.rawPath.orEmpty().isEmpty() && uri.rawQuery == null && uri.rawUserInfo == null && uri.rawFragment == null)
        val redirect = URI(callback)
        require(redirect.scheme == "https" && redirect.host in setOf("chatgpt.com", "chat.openai.com") && redirect.rawUserInfo == null && redirect.rawFragment == null && redirect.port in setOf(-1, 443))
        require(properties.environment == RuntimeEnvironment.PRODUCTION && owner in properties.allowedAdminEmails())
        require(storageKey.size == 32 && clientSecretHash.startsWith("{bcrypt}"))
        require(defaultCodexModel.isNotBlank() && defaultClaudeModel.isNotBlank())
    }
}
