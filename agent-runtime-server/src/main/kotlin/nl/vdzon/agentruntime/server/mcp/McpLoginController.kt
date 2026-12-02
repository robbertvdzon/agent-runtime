package nl.vdzon.agentruntime.server.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jwt.SignedJWT
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import nl.vdzon.agentruntime.server.config.AdminAuthService
import nl.vdzon.agentruntime.server.config.RuntimeProperties
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.context.HttpSessionSecurityContextRepository
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.security.web.savedrequest.HttpSessionRequestCache
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import java.security.SecureRandom
import java.security.MessageDigest
import java.util.Base64
import java.net.URI
import org.springframework.web.util.HtmlUtils.htmlEscape
import org.slf4j.LoggerFactory

data class McpGoogleLogin(val idToken: String)

@RestController
@ConditionalOnProperty(name = ["AR_MCP_ENABLED"], havingValue = "true")
class McpLoginController(private val settings: McpSettings, private val secrets: RuntimeProperties,
    private val auth: AdminAuthService, private val mapper: ObjectMapper, private val repository: HttpSessionSecurityContextRepository) {
    private val log = LoggerFactory.getLogger(javaClass)
    private fun reject(reason: String): Nothing {
        log.warn("MCP_LOGIN_REJECTED reason={}", reason)
        throw ResponseStatusException(HttpStatus.FORBIDDEN, "MCP_LOGIN_$reason")
    }
    @GetMapping("/mcp/login", produces = ["text/html"])
    fun loginPage(request: HttpServletRequest, response: HttpServletResponse): String {
        response.setHeader("Cache-Control", "no-store")
        // GIS gebruikt de origin voor zijn herkomstcontrole; verberg wel pad en query
        // voor externe bestemmingen. Zie de officiële Google Identity Services-setup.
        response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin")
        val csrf = request.getAttribute(CsrfToken::class.java.name) as CsrfToken
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        request.session.setAttribute("mcp-google-nonce", nonce)
        fun json(s: String) = mapper.writeValueAsString(s).replace("<", "\\u003c")
        return """<!doctype html><html lang="nl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>ChatGPT koppelen — Agent Runtime</title></head><body><main><h1>ChatGPT koppelen</h1>
<p>Meld je aan met het Google-account van de eigenaar van Agent Runtime. Daarna kies je de rechten voor ChatGPT.</p>
<div id="google"></div><p id="status" role="status">Google-login laden…</p></main>
<script>function ready(){google.accounts.id.initialize({client_id:${json(secrets.googleClientId)},nonce:${json(nonce)},callback:async r=>{
const status=document.getElementById('status');status.textContent='Aanmelden…';
try{const result=await fetch('/mcp/login',{method:'POST',headers:{'Content-Type':'application/json',${json(csrf.headerName)}:${json(csrf.token)}},body:JSON.stringify({idToken:r.credential})});
if(!result.ok){const detail=await result.json().catch(()=>({}));const reason=detail.message||'';
throw Error(reason==='MCP_LOGIN_OWNER'||reason==='E-mailadres niet toegestaan'?'Gebruik het Google-account waarmee je bij Agent Runtime bent aangemeld.':result.status===401?'Google-aanmelding kon niet worden bevestigd. Probeer opnieuw.':'De aanmeldingssessie kon niet worden bevestigd. Vernieuw de pagina en probeer opnieuw.')}
const data=await result.json();location.assign(data.next)}catch(error){status.textContent=error.message||'Aanmelden mislukt. Vernieuw de pagina en probeer opnieuw.'}}});
google.accounts.id.renderButton(document.getElementById('google'),{theme:'outline',size:'large'});document.getElementById('status').textContent='Meld je aan om verder te gaan.'}</script>
<script src="https://accounts.google.com/gsi/client" async defer onload="ready()"></script></body></html>"""
    }
    @PostMapping("/mcp/login")
    fun login(@RequestBody body: McpGoogleLogin, request: HttpServletRequest, response: HttpServletResponse): Map<String, String> {
        response.setHeader("Cache-Control", "no-store")
        if (request.getHeader("Origin") != settings.base) reject("ORIGIN")
        if (body.idToken.length > 16384) reject("TOKEN_SIZE")
        val session = request.getSession(false) ?: reject("SESSION")
        val nonce = session.getAttribute("mcp-google-nonce") as? String ?: reject("SESSION_EXPIRED")
        // Eerst handtekening/audience/issuer/vervaldatum/verified-email/allowlist controleren.
        val identity = auth.login(body.idToken).username
        val actualNonce = runCatching { SignedJWT.parse(body.idToken).jwtClaimsSet.getStringClaim("nonce") }.getOrNull().orEmpty()
        if (identity != settings.owner) reject("OWNER")
        if (!MessageDigest.isEqual(nonce.toByteArray(), actualNonce.toByteArray())) reject("NONCE")
        session.removeAttribute("mcp-google-nonce")
        request.changeSessionId()
        session.maxInactiveInterval = 600
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = UsernamePasswordAuthenticationToken.authenticated(identity, null, emptyList())
        SecurityContextHolder.setContext(context)
        repository.saveContext(context, request, response)
        val saved = HttpSessionRequestCache().getRequest(request, response)?.redirectUrl
        // Alleen de vaste eigen autorisatie-URL; nooit een model- of browserargument als redirect.
        val savedUri = saved?.let { runCatching { URI(it) }.getOrNull() }
        val next = if (savedUri?.rawPath == "/oauth2/authorize" && savedUri.rawQuery != null)
            settings.base + "/oauth2/authorize?" + savedUri.rawQuery else settings.base + "/mcp/connected"
        return mapOf("next" to next)
    }
    @GetMapping("/mcp/connected", produces = ["text/html"])
    fun connected() = "<html lang=nl><title>Agent Runtime</title><p>Aangemeld. Begin de koppeling vanuit ChatGPT om rechten te kiezen.</p></html>"

    @GetMapping("/mcp/consent", produces = ["text/html"])
    fun consent(@RequestParam("client_id") clientId: String, @RequestParam state: String,
        @RequestParam scope: String, request: HttpServletRequest, response: HttpServletResponse): String {
        if (request.userPrincipal?.name != settings.owner || clientId != settings.clientId || state.length > 1024) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        val scopes = scope.split(" ").filter { it.isNotBlank() }
        if (scopes.isEmpty() || scopes.any { it !in settings.scopes }) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        response.setHeader("Cache-Control", "no-store")
        response.setHeader("Referrer-Policy", "no-referrer")
        val descriptions = mapOf("agents:read" to "Status van toegestane codeopdrachten en eigen AI-opdrachten lezen",
            "agents:run" to "Codex of Claude starten voor een AI-opdracht of codewerk in een geregistreerde repository. Codewerk gebruikt een eigen werkbranch en kan na geslaagde controles naar die branch worden gepusht; geen automatische merge of deployment.",
            "agents:cancel" to "Eigen via deze koppeling gestarte opdrachten stoppen")
        val checkboxes = scopes.joinToString("") { "<p><label><input type=checkbox name=scope value=\"${htmlEscape(it)}\" checked>${htmlEscape(descriptions.getValue(it))}</label></p>" }
        return """<!doctype html><html lang="nl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>Toestemming voor ChatGPT</title></head>
<body><main><h1>ChatGPT toegang geven tot Agent Runtime</h1><p>Kies wat ChatGPT mag doen. De resultaten kunnen in je ChatGPT-gesprek terechtkomen.</p>
<p>Een toegangstoken geldt 10 minuten. De verbinding kan maximaal 7 dagen worden vernieuwd. Je kunt de verbinding intrekken.</p>
<form method="post" action="/oauth2/authorize"><input type="hidden" name="client_id" value="${htmlEscape(clientId)}"><input type="hidden" name="state" value="${htmlEscape(state)}">
$checkboxes<button type="submit">Deze rechten toestaan</button></form>
<form method="post" action="/oauth2/authorize"><input type="hidden" name="client_id" value="${htmlEscape(clientId)}"><input type="hidden" name="state" value="${htmlEscape(state)}"><button type="submit">Weigeren</button></form></main></body></html>"""
    }
}
