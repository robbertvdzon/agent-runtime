package nl.vdzon.agentruntime.server.mcp

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient
import org.springframework.security.oauth2.core.ClientAuthenticationMethod
import java.util.Base64

class McpStateCipherTest {
    private val key = ByteArray(32) { 21 }
    private fun grant(): OAuth2Authorization = OAuth2Authorization.withRegisteredClient(RegisteredClient.withId("chatgpt")
        .clientId("test").clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri("https://chatgpt.com/test").build())
        .principalName("owner@test.example").authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).build()
    @Test fun `ciphertext is uniek en wijzigingen worden geweigerd`() {
        val cipher = McpStateCipher(key)
        val a = cipher.encrypt(grant())
        assertNotEquals(a, cipher.encrypt(grant()))
        assertTrue(cipher.decrypt(a) is OAuth2Authorization)
        val bytes = Base64.getDecoder().decode(a)
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { cipher.decrypt(Base64.getEncoder().encodeToString(bytes)) }
        assertThrows(Exception::class.java) { McpStateCipher(ByteArray(32) { 22 }).decrypt(a) }
    }
    @Test fun `alleen toegestane serialiseerbare klassen worden gelezen`() {
        val cipher = McpStateCipher(key)
        assertThrows(Exception::class.java) { cipher.decrypt(cipher.encrypt(java.io.File("/tmp/geen-bestand-lezen"))) }
    }
    @Test fun `duurzame opslag overleeft nieuwe service en verliest geen gelijktijdige wijziging`() {
        val store = McpTestStore()
        val a = McpAuthorizationStore(store, McpStateCipher(key))
        val b = McpAuthorizationStore(store, McpStateCipher(key))
        val grant = grant()
        a.save(grant)
        val seenA = a.findById(grant.id)!!
        val seenB = b.findById(grant.id)!!
        a.save(OAuth2Authorization.from(seenA).attribute("test", "eerste wijziging").build())
        assertThrows(OAuth2AuthenticationException::class.java) { b.save(OAuth2Authorization.from(seenB).attribute("test", "verloren wijziging").build()) }
        assertEquals("eerste wijziging", b.findById(grant.id)!!.getAttribute<String>("test"))
        assertNotNull(b.findById(grant.id)!!.getAttribute<Any>("mcpExpiresAt"))
        b.remove(b.findById(grant.id)!!)
        assertNull(a.findById(grant.id))
    }
    @Test fun `verkeerde tokenindex of documentbinding geeft geen andere grant terug`() {
        val cipher = McpStateCipher(key)
        val grant = grant()
        val record = McpStoredState(cipher.encrypt(grant), 1)
        val store = object : McpStateStore by McpTestStore() {
            override fun find(index: String) = record
            override fun get(id: String) = record
        }
        val service = McpAuthorizationStore(store, cipher)
        assertNull(service.findByToken("een-ander-token", null))
        assertNull(service.findById("een-ander-document"))
        assertNotNull(service.findById(grant.id))
    }
}
