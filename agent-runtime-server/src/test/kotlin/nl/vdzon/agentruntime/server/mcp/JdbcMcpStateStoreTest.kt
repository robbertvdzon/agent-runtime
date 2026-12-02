package nl.vdzon.agentruntime.server.mcp

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.core.io.ClassPathResource
import java.time.Instant
import java.util.UUID

class JdbcMcpStateStoreTest {
    private val source = DriverManagerDataSource("jdbc:h2:mem:mcp-${UUID.randomUUID()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "")
    private val jdbc = JdbcTemplate(source)
    private val store: JdbcMcpStateStore
    init {
        ResourceDatabasePopulator(ClassPathResource("db/migration/V14__mcp_oauth.sql")).execute(source)
        store = JdbcMcpStateStore(jdbc, DataSourceTransactionManager(source))
    }
    @Test fun `SQL storage persists indexes and rejects stale changes atomically`() {
        val expiry = Instant.now().plusSeconds(600)
        store.save("a", null, "encrypted-one", setOf("hash-one"), expiry)
        assertEquals(McpStoredState("encrypted-one", 1), store.find("hash-one"))
        val afterRestart = JdbcMcpStateStore(jdbc, DataSourceTransactionManager(source))
        assertEquals(store.get("a"), afterRestart.get("a"))
        store.save("a", 1, "encrypted-two", setOf("hash-two"), expiry)
        assertThrows(IllegalStateException::class.java) { afterRestart.save("a", 1, "stale", setOf("stale-index"), expiry) }
        assertNull(store.find("hash-one")); assertNull(store.find("stale-index"))
        assertEquals(McpStoredState("encrypted-two", 2), store.get("a"))
        // Index conflict rolls back the state row AND deleted indexes, not only the insert.
        store.save("b", null, "encrypted-b", setOf("hash-b"), expiry)
        assertThrows(Exception::class.java) { store.save("a", 2, "bad", setOf("hash-b"), expiry) }
        assertEquals(McpStoredState("encrypted-two", 2), store.find("hash-two"))
        store.remove("a"); assertNull(store.find("hash-two")); assertNull(store.get("a"))
    }
    @Test fun `expired grants cannot be read and cleanup removes their index`() {
        store.save("expired", null, "expired", setOf("old"), Instant.now().minusSeconds(1))
        assertNull(store.get("expired")); assertNull(store.find("old")); assertTrue(store.list().isEmpty())
        store.cleanup()
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM runtime_mcp_oauth_index", Int::class.java))
    }
}
