package nl.vdzon.agentruntime.server.mcp

import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2Token
import org.springframework.security.oauth2.server.authorization.*
import java.io.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Alleen geauthenticeerde ciphertext wordt gedeserialiseerd; geen netwerk-/modelinvoer. */
class McpStateCipher(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    fun encrypt(value: Serializable): String {
        val bytes = ByteArrayOutputStream().also { out -> ObjectOutputStream(out).use { it.writeObject(value) } }.toByteArray()
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD("ar-mcp-oauth-v1".toByteArray())
        return Base64.getEncoder().encodeToString(nonce + cipher.doFinal(bytes))
    }
    fun decrypt(value: String): Any {
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.size in 29..1_000_000)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD("ar-mcp-oauth-v1".toByteArray())
        val plain = cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        return ObjectInputStream(ByteArrayInputStream(plain)).use {
            // Spring bewaart de vaste issuer-claim als java.net.URL. Dit is serverstaat,
            // met AEAD geauthenticeerd vóór deserialisatie; geen client-bestand of JSON.
            it.setObjectInputFilter(ObjectInputFilter.Config.createFilter("maxdepth=50;maxrefs=20000;maxbytes=1000000;java.lang.*;java.util.**;java.time.*;java.math.*;java.net.URL;org.springframework.security.**;!*"))
            it.readObject()
        }
    }
}

data class McpStoredState(val value: String, val revision: Long)
interface McpStateStore {
    fun get(id: String): McpStoredState?
    fun find(index: String): McpStoredState?
    fun save(id: String, expectedRevision: Long?, value: String, indexes: Set<String>, expires: Instant)
    fun remove(id: String)
    fun list(): List<McpStoredState>
}

/** Spring verwerkt PKCE/redirect/client/expiry; deze adapter bewaart de protocolstaat duurzaam. */
class McpAuthorizationStore(private val store: McpStateStore, private val cipher: McpStateCipher) : OAuth2AuthorizationService {
    private val revisions = ThreadLocal.withInitial { mutableMapOf<String, Long>() }
    fun clearRequest() = revisions.remove()
    private fun decode(record: McpStoredState?): OAuth2Authorization? {
        if (record == null) return null
        // Verkeerde sleutel, beschadigde staat of incompatibele upgrade: opnieuw koppelen,
        // nooit een ruwe deserialisatie-/crypto-exception aan de client doorgeven.
        return runCatching { cipher.decrypt(record.value) as OAuth2Authorization }.getOrNull()
            ?.also { revisions.get()[it.id] = record.revision }
    }
    override fun findById(id: String) = decode(store.get(id))?.takeIf { it.id == id }
    override fun findByToken(token: String, tokenType: OAuth2TokenType?) = decode(store.find(hash(token)))
        ?.takeIf { it.getToken<OAuth2Token>(token) != null || it.getAttribute<String>("state") == token }
    override fun save(authorization: OAuth2Authorization) {
        val tokens = listOfNotNull<OAuth2Token>(authorization.accessToken?.token, authorization.refreshToken?.token,
            authorization.getToken(OAuth2AuthorizationCode::class.java)?.token)
        val indexes = tokens.map { hash(it.tokenValue) }.toMutableSet()
        authorization.getAttribute<String>("state")?.let { indexes.add(hash(it)) }
        val deadline = authorization.getAttribute<Instant>("mcpExpiresAt") ?: Instant.now().plusSeconds(7 * 86400)
        val persisted = OAuth2Authorization.from(authorization).attribute("mcpExpiresAt", deadline).build()
        val expiry = minOf(deadline, tokens.mapNotNull { it.expiresAt }.maxOrNull() ?: Instant.now().plusSeconds(600))
        val revision = revisions.get()[authorization.id]
        try { store.save(authorization.id, revision, cipher.encrypt(persisted), indexes, expiry) }
        catch (e: Exception) { throw OAuth2AuthenticationException(OAuth2Error("invalid_grant")) }
        revisions.get()[authorization.id] = (revision ?: 0) + 1
    }
    override fun remove(authorization: OAuth2Authorization) { store.remove(authorization.id); revisions.get().remove(authorization.id) }
    fun connections(owner: String): List<OAuth2Authorization> = store.list().mapNotNull { decode(it) }.filter { it.principalName == owner }
    companion object {
        fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
