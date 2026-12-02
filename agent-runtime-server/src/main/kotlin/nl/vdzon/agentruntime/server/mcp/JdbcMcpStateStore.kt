package nl.vdzon.agentruntime.server.mcp

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.scheduling.annotation.Scheduled
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Versleutelde serverstaat; tokenindexen bevatten uitsluitend hashes. CAS en indexen zijn atomisch. */
@Component
@ConditionalOnProperty(name = ["AR_MCP_ENABLED"], havingValue = "true")
class JdbcMcpStateStore(private val jdbc: JdbcTemplate, transactions: PlatformTransactionManager) : McpStateStore {
    private val tx = TransactionTemplate(transactions)
    override fun get(id: String): McpStoredState? = jdbc.query("SELECT encrypted_value,revision FROM runtime_mcp_oauth_state WHERE id=? AND expires_at>CURRENT_TIMESTAMP",
        { rs, _ -> McpStoredState(rs.getString(1), rs.getLong(2)) }, id).firstOrNull()
    override fun find(index: String): McpStoredState? = jdbc.query("SELECT s.encrypted_value,s.revision FROM runtime_mcp_oauth_state s JOIN runtime_mcp_oauth_index i ON i.authorization_id=s.id WHERE i.token_hash=? AND s.expires_at>CURRENT_TIMESTAMP",
        { rs, _ -> McpStoredState(rs.getString(1), rs.getLong(2)) }, index).firstOrNull()
    override fun list(): List<McpStoredState> = jdbc.query("SELECT encrypted_value,revision FROM runtime_mcp_oauth_state WHERE expires_at>CURRENT_TIMESTAMP ORDER BY expires_at DESC LIMIT 100") { rs, _ -> McpStoredState(rs.getString(1), rs.getLong(2)) }
    override fun save(id: String, expectedRevision: Long?, value: String, indexes: Set<String>, expires: Instant) {
        tx.executeWithoutResult {
            val expiry = OffsetDateTime.ofInstant(expires, ZoneOffset.UTC)
            if (expectedRevision == null) jdbc.update("INSERT INTO runtime_mcp_oauth_state(id,encrypted_value,revision,expires_at) VALUES(?,?,1,?)", id, value, expiry)
            else check(jdbc.update("UPDATE runtime_mcp_oauth_state SET encrypted_value=?,revision=revision+1,expires_at=? WHERE id=? AND revision=?", value, expiry, id, expectedRevision) == 1) { "Concurrent gewijzigde autorisatie" }
            jdbc.update("DELETE FROM runtime_mcp_oauth_index WHERE authorization_id=?", id)
            indexes.forEach { hash -> jdbc.update("INSERT INTO runtime_mcp_oauth_index(token_hash,authorization_id) VALUES(?,?)", hash, id) }
        }
    }
    override fun remove(id: String) { jdbc.update("DELETE FROM runtime_mcp_oauth_state WHERE id=?", id) }
    @Scheduled(fixedDelay = 3600000)
    fun cleanup() { jdbc.update("DELETE FROM runtime_mcp_oauth_state WHERE expires_at<CURRENT_TIMESTAMP") }
}
