package nl.vdzon.agentruntime.server.mcp

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.oauth2.core.*
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient
import org.springframework.security.oauth2.server.authorization.config.annotation.web.configurers.OAuth2AuthorizationServerConfigurer
import org.springframework.security.oauth2.server.authorization.settings.*
import org.springframework.security.oauth2.server.authorization.token.*
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint
import org.springframework.security.web.context.HttpSessionSecurityContextRepository
import org.springframework.security.web.context.SecurityContextHolderFilter
import org.springframework.security.web.util.matcher.AntPathRequestMatcher
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Duration

/** Bestaande API's houden hun bestaande ApiSecurity-gate, ook wanneer MCP uit staat. */
@Configuration
class ExistingApiSecurityConfig {
    @Bean @Order(3)
    fun existingApiSecurity(http: HttpSecurity): SecurityFilterChain = http
        .authorizeHttpRequests { it.anyRequest().permitAll() }.csrf { it.disable() }.build()
}

@Configuration
@ConditionalOnProperty(name = ["AR_MCP_ENABLED"], havingValue = "true")
class McpSecurityConfig {
    @Bean fun mcpStateCipher(settings: McpSettings) = McpStateCipher(settings.storageKey)
    @Bean fun mcpAuthorizations(store: McpStateStore, cipher: McpStateCipher) = McpAuthorizationStore(store, cipher)
    @Bean fun mcpContextRepository() = HttpSessionSecurityContextRepository()
    @Bean fun mcpClients(settings: McpSettings) = InMemoryRegisteredClientRepository(
        RegisteredClient.withId("chatgpt").clientId(settings.clientId).clientName("ChatGPT — Agent Runtime")
            .clientSecret(settings.clientSecretHash)
            .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
            .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
            .redirectUri(settings.callback).scopes { it.addAll(settings.scopes) }
            .clientSettings(ClientSettings.builder().requireProofKey(true).requireAuthorizationConsent(true).build())
            .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                .accessTokenTimeToLive(Duration.ofMinutes(10)).refreshTokenTimeToLive(Duration.ofDays(7))
                .reuseRefreshTokens(false).authorizationCodeTimeToLive(Duration.ofMinutes(2)).build())
            .build()
    )
    @Bean fun mcpServerSettings(settings: McpSettings): AuthorizationServerSettings = AuthorizationServerSettings.builder()
        .issuer(settings.base).build()

    @Bean fun mcpTokenGenerator(settings: McpSettings): OAuth2TokenGenerator<out OAuth2Token> {
        val access = OAuth2AccessTokenGenerator()
        access.setAccessTokenCustomizer { context -> context.claims.audience(listOf(settings.resource)) }
        return DelegatingOAuth2TokenGenerator(access, OAuth2RefreshTokenGenerator())
    }

    @Bean @Order(1)
    fun authorizationSecurity(http: HttpSecurity, settings: McpSettings, authorizations: McpAuthorizationStore): SecurityFilterChain {
        val oauth = OAuth2AuthorizationServerConfigurer.authorizationServer()
        http.securityMatcher(oauth.endpointsMatcher)
            .with(oauth) { it.authorizationConsentService(object : org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService {
                // Elke nieuwe verbinding vraagt opnieuw toestemming. Bestaande grants bevatten
                // de verleende scopes zelf en blijven na herstart bruikbaar.
                override fun save(consent: org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsent) {}
                override fun remove(consent: org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsent) {}
                override fun findById(clientId: String, principal: String): org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsent? = null
            })
                .authorizationEndpoint { endpoint -> endpoint.consentPage(settings.base + "/mcp/consent") } }
            .authorizeHttpRequests { it.anyRequest().authenticated() }
            .exceptionHandling { it.authenticationEntryPoint(LoginUrlAuthenticationEntryPoint(settings.base + "/mcp/login")) }
            .addFilterBefore(object : OncePerRequestFilter() {
                override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
                    try {
                        authorizations.clearRequest()
                        response.setHeader("Cache-Control", "no-store")
                        // Eén resource, geen tokenuitwisseling of client_credentials. Een opgegeven
                        // resource moet exact overeenkomen, op zowel authorize als token.
                        val resources = request.getParameterValues("resource")
                        if (resources != null && (resources.size != 1 || resources[0] != settings.resource)) {
                            response.status = 400; response.contentType = "application/json"
                            response.writer.write("{\"error\":\"invalid_target\"}"); return
                        }
                        chain.doFilter(request, response)
                    } finally { authorizations.clearRequest() }
                }
            }, SecurityContextHolderFilter::class.java)
        return http.build()
    }

    @Bean @Order(2)
    fun mcpWebSecurity(http: HttpSecurity, repository: HttpSessionSecurityContextRepository): SecurityFilterChain = http
        .securityMatcher("/mcp", "/mcp/**", "/.well-known/oauth-protected-resource/**")
        .authorizeHttpRequests { it.anyRequest().permitAll() }
        .securityContext { it.securityContextRepository(repository) }
        .csrf { it.ignoringRequestMatchers(AntPathRequestMatcher("/mcp")) }
        .build()
}
