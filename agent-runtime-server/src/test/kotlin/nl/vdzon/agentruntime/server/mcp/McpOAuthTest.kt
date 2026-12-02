package nl.vdzon.agentruntime.server.mcp

import nl.vdzon.agentruntime.server.config.AdminAuthService
import nl.vdzon.agentruntime.server.config.RuntimeProperties
import nl.vdzon.agentruntime.server.config.LoginResponse
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.MACSigner
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import org.mockito.Mockito.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestComponent
import org.springframework.context.annotation.Configuration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.web.util.UriComponentsBuilder
import java.security.MessageDigest
import java.util.Base64
import java.net.URLDecoder

private const val BASE = "https://runtime.example.test"
private const val OWNER = "owner@example.test"
private const val CLIENT = "agent-runtime-chatgpt"
private const val SECRET = "alleen-een-testgeheim"
private const val CALLBACK = "https://chatgpt.com/connector/oauth/test"

@Configuration
@TestComponent
@EnableAutoConfiguration
@Import(McpSecurityConfig::class, ExistingApiSecurityConfig::class, McpController::class, McpLoginController::class, McpConnectionsController::class, nl.vdzon.agentruntime.server.config.ApiSecurity::class)
class McpTestApplication {
    @Bean fun settings(): McpSettings = mock(McpSettings::class.java).also {
        `when`(it.base).thenReturn(BASE); `when`(it.resource).thenReturn("$BASE/mcp")
        `when`(it.owner).thenReturn(OWNER); `when`(it.clientId).thenReturn(CLIENT)
        `when`(it.clientSecretHash).thenReturn("{bcrypt}" + BCryptPasswordEncoder().encode(SECRET))
        `when`(it.callback).thenReturn(CALLBACK); `when`(it.storageKey).thenReturn(ByteArray(32) { 42 })
        `when`(it.scopes).thenReturn(setOf("agents:read", "agents:run", "agents:cancel"))
    }
    @Bean fun secrets() = RuntimeProperties(adminEmails = OWNER, googleClientId = "test-client")
    @Bean fun auth(): AdminAuthService = mock(AdminAuthService::class.java)
    @Bean fun store(jdbc: org.springframework.jdbc.core.JdbcTemplate, tx: org.springframework.transaction.PlatformTransactionManager) = JdbcMcpStateStore(jdbc, tx)
    @Bean fun actions(): McpAgentActions = mock(McpAgentActions::class.java, org.mockito.stubbing.Answer { mapOf("ok" to true) })
}

@SpringBootTest(classes = [McpTestApplication::class], properties = ["AR_MCP_ENABLED=true", "agent-runtime.admin-emails=owner@example.test", "agent-runtime.google-client-id=test-client"])
@AutoConfigureMockMvc
class McpOAuthTest {
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var store: JdbcMcpStateStore
    @Autowired lateinit var jdbc: org.springframework.jdbc.core.JdbcTemplate
    @Autowired lateinit var authorizations: McpAuthorizationStore
    @Autowired lateinit var auth: AdminAuthService
    private val verifier = "a".repeat(64)
    @BeforeEach fun resetStore() { jdbc.update("DELETE FROM runtime_mcp_oauth_state"); authorizations.clearRequest() }
    private fun authorize(scope: String = "agents:read", callback: String = CALLBACK, challenge: String? = null): String {
        val pkce = challenge ?: Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val response = mvc.perform(get("/oauth2/authorize").secure(true).with(user(OWNER))
            .queryParam("response_type", "code").queryParam("client_id", CLIENT).queryParam("redirect_uri", callback)
            .queryParam("scope", scope).queryParam("state", "client-test-state").queryParam("resource", "$BASE/mcp")
            .queryParam("code_challenge", pkce).queryParam("code_challenge_method", "S256")).andReturn().response
        assertEquals(302, response.status, response.contentAsString)
        return response.redirectedUrl!!
    }
    private fun code(scope: String = "agents:read"): String {
        val consent = authorize(scope)
        val query = UriComponentsBuilder.fromUriString(consent).build().queryParams
        query.getFirst("code")?.let { return URLDecoder.decode(it, Charsets.UTF_8) }
        val response = mvc.perform(post("/oauth2/authorize").secure(true).with(user(OWNER))
            .param("client_id", CLIENT).param("state", URLDecoder.decode(query.getFirst("state")!!, Charsets.UTF_8))
            .param("scope", *scope.split(" ").toTypedArray())).andReturn().response
        assertEquals(302, response.status, response.contentAsString)
        val callback = UriComponentsBuilder.fromUriString(response.redirectedUrl!!).build().queryParams
        assertEquals("client-test-state", callback.getFirst("state"), response.redirectedUrl)
        return callback.getFirst("code")?.let { URLDecoder.decode(it, Charsets.UTF_8) } ?: error(response.redirectedUrl!!)
    }
    private fun token(code: String, verifier: String = this.verifier, secret: String = SECRET) = mvc.perform(post("/oauth2/token")
        .secure(true).with(httpBasic(CLIENT, secret)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
        .param("grant_type", "authorization_code").param("code", code).param("redirect_uri", CALLBACK)
        .param("code_verifier", verifier).param("resource", "$BASE/mcp")).andReturn().response
    private fun access(scope: String = "agents:read"): String {
        val response = token(code(scope)); assertEquals(200, response.status, response.contentAsString)
        return mapper.readTree(response.contentAsString).path("access_token").asText()
    }
    private fun rpc(token: String? = null, name: String = "agents_catalog", args: Map<String, Any> = emptyMap()) = mvc.perform(post("/mcp").secure(true)
        .contentType(MediaType.APPLICATION_JSON).apply { if (token != null) header("Authorization", "Bearer $token") }
        .content(mapper.writeValueAsBytes(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call", "params" to mapOf("name" to name, "arguments" to args))))).andReturn().response

    @Test fun `metadata en anonieme toegang`() {
        val response = mvc.perform(get("/.well-known/oauth-authorization-server")).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        assertTrue(response.contentAsString.contains("S256"))
        assertEquals(401, rpc().status)
        assertEquals(401, rpc("ongeldig").status)
    }
    @Test fun `PKCE toestemming token en scoped agentfunctie`() {
        val response = rpc(access())
        assertEquals(200, response.status, response.contentAsString)
        assertFalse(mapper.readTree(response.contentAsString).path("result").path("isError").asBoolean())
    }
    @Test fun `code is eenmalig en PKCE wordt gecontroleerd`() {
        val code = code()
        assertEquals(400, token(code, "b".repeat(64)).status)
        val fresh = code()
        assertEquals(200, token(fresh).status)
        assertEquals(400, token(fresh).status)
    }
    @Test fun `verkeerd clientgeheim wordt geweigerd`() {
        assertEquals(401, token(code(), secret = "fout").status)
    }
    @Test fun `scope beschermt starten en annuleren en geen bankfunctie`() {
        val token = access()
        assertEquals(403, rpc(token, "agents_cancel", mapOf("id" to "x")).status)
        assertEquals(403, rpc(token, "agents_start", mapOf("engine" to "codex", "instruction" to "x", "requestId" to "x")).status)
        assertTrue(rpc(token, "bank_accounts").contentAsString.contains("Onbekende tool"))
    }
    @Test fun `verkeerde resource en redirect worden geweigerd`() {
        val response = mvc.perform(get("/oauth2/authorize").param("resource", "https://evil.example/mcp")).andReturn().response
        assertEquals(400, response.status)
        val bad = mvc.perform(get("/oauth2/authorize").with(user(OWNER)).queryParam("client_id", CLIENT).queryParam("response_type", "code").queryParam("redirect_uri", "https://evil.example/callback")).andReturn().response
        assertEquals(400, bad.status)
        assertNull(bad.redirectedUrl)
    }
    @Test fun `refresh rotatie en intrekken`() {
        val issuedResponse = token(code())
        assertEquals(200, issuedResponse.status, issuedResponse.contentAsString)
        val issued = mapper.readTree(issuedResponse.contentAsString)
        val refresh = issued.path("refresh_token").asText()
        val refreshed = mvc.perform(post("/oauth2/token").secure(true).with(httpBasic(CLIENT, SECRET))
            .param("grant_type", "refresh_token").param("refresh_token", refresh)).andReturn().response
        assertEquals(200, refreshed.status, refreshed.contentAsString)
        val renewed = mapper.readTree(refreshed.contentAsString)
        assertNotEquals(refresh, renewed.path("refresh_token").asText())
        assertEquals(401, rpc(issued.path("access_token").asText()).status)
        val revoked = mvc.perform(post("/oauth2/revoke").secure(true).with(httpBasic(CLIENT, SECRET))
            .param("token", renewed.path("refresh_token").asText())).andReturn().response
        assertEquals(200, revoked.status, revoked.contentAsString)
        assertEquals(401, rpc(renewed.path("access_token").asText()).status)
    }
    @Test fun `login vereist sessie CSRF en origin`() {
        assertEquals(403, mvc.perform(post("/mcp/login").contentType(MediaType.APPLICATION_JSON).content("{\"idToken\":\"x\"}")).andReturn().response.status)
        assertEquals(403, mvc.perform(post("/mcp/login").with(csrf()).header("Origin", "https://evil.example")
            .contentType(MediaType.APPLICATION_JSON).content("{\"idToken\":\"x\"}")).andReturn().response.status)
        val page = mvc.perform(get("/mcp/login").secure(true)).andReturn().response
        assertEquals(200, page.status, page.contentAsString)
        assertTrue(page.contentAsString.contains("nonce:"))
        assertEquals("strict-origin-when-cross-origin", page.getHeader("Referrer-Policy"))
    }
    private fun googleToken(nonce: String) = SignedJWT(JWSHeader(JWSAlgorithm.HS256), JWTClaimsSet.Builder().claim("nonce", nonce).build()).also { it.sign(MACSigner(ByteArray(32) { 17 })) }.serialize()
    @Test fun `echte loginpoort nonce eigenaar en eenmaligheid`() {
        val page = mvc.perform(get("/mcp/login").secure(true)).andReturn()
        val session = page.request.session as MockHttpSession
        val nonce = session.getAttribute("mcp-google-nonce") as String
        // Gebruik het werkelijk gerenderde (XOR-gemaskeerde) token, net als de browser;
        // csrf() zou de echte request-handler vervangen en deze flow niet controleren.
        val csrfToken = Regex("\"X-CSRF-TOKEN\":\"([^\"]+)\"").find(page.response.contentAsString)!!.groupValues[1]
        val wrongNonce = googleToken("verkeerd")
        `when`(auth.login(wrongNonce)).thenReturn(LoginResponse("niet-gebruikt", OWNER))
        fun login(token: String) = mvc.perform(post("/mcp/login").secure(true).session(session).header("X-CSRF-TOKEN", csrfToken)
            .header("Origin", BASE).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(mapOf("idToken" to token)))).andReturn().response
        assertEquals(403, login(wrongNonce).status)
        val rightNonce = googleToken(nonce)
        `when`(auth.login(rightNonce)).thenReturn(LoginResponse("niet-gebruikt", "ander@example.test"))
        assertEquals(403, login(rightNonce).status)
        `when`(auth.login(rightNonce)).thenReturn(LoginResponse("niet-gebruikt", OWNER))
        assertEquals(200, login(rightNonce).status)
        assertNull(session.getAttribute("mcp-google-nonce"))
        assertEquals(403, login(rightNonce).status)
        verify(auth, atLeastOnce()).login(rightNonce)
    }
    @Test fun `management sessie kan intrekken maar MCP en consument kunnen dat niet`() {
        val token = access()
        assertEquals(401, mvc.perform(get("/v2/management/mcp/connections").header("Authorization", "Bearer $token")).andReturn().response.status)
        assertEquals(403, mvc.perform(get("/v2/management/mcp/connections").header("Authorization", "Bearer local-software-factory-token")).andReturn().response.status)
        val grant = authorizations.findByToken(token, null)!!
        val response = mvc.perform(delete("/v2/management/mcp/connections/${grant.id}").header("Authorization", "Bearer local-admin-token")).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(401, rpc(token).status)
    }

}
