package nl.vdzon.agentruntime.server.mcp

import java.time.Instant

/** Hetzelfde compare-and-set-contract als de Firestore-transactie, zonder productieverbinding. */
class McpTestStore : McpStateStore {
    private data class Entry(val state: McpStoredState, val indexes: Set<String>, val expires: Instant)
    private val entries = mutableMapOf<String, Entry>()
    @Synchronized override fun get(id: String) = entries[id]?.takeIf { it.expires > Instant.now() }?.state
    @Synchronized override fun find(index: String) = entries.values.find { index in it.indexes && it.expires > Instant.now() }?.state
    @Synchronized override fun save(id: String, expectedRevision: Long?, value: String, indexes: Set<String>, expires: Instant) {
        check(entries[id]?.state?.revision == expectedRevision) { "Concurrent gewijzigde autorisatie" }
        entries[id] = Entry(McpStoredState(value, (expectedRevision ?: 0) + 1), indexes, expires)
    }
    @Synchronized override fun remove(id: String) { entries.remove(id) }
    @Synchronized override fun list() = entries.values.filter { it.expires > Instant.now() }.map { it.state }
    @Synchronized fun clear() { entries.clear() }
}
