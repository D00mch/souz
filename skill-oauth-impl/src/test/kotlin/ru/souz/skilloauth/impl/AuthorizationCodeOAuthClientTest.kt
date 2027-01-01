package ru.souz.skilloauth.impl

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import ru.souz.skilloauth.SkillOAuthException

internal fun testOAuthConfig(
    extraAuthorizeParams: Map<String, String> = emptyMap(),
    mcp: McpOAuthConfig? = null,
) = AuthorizationCodeOAuthConfig(
    name = "test-provider",
    authorizeEndpoint = "https://provider.example/authorize",
    tokenEndpoint = "https://provider.example/token",
    clientId = "client + &",
    clientSecret = "secret + &",
    redirectUri = "https://backend.example/oauth/callback",
    allowedApiHosts = setOf("api.provider.example"),
    extraAuthorizeParams = extraAuthorizeParams,
    authorizationScheme = if (mcp == null) "OAuth" else "Bearer",
    mcp = mcp,
)

class AuthorizationCodeOAuthClientTest {
    private val mcpConfig = testOAuthConfig(mcp = McpOAuthConfig("https://provider.example/mcp", setOf("read")))

    @Test
    fun `buildAuthorizeUrl appends extraAuthorizeParams verbatim`() {
        val config = testOAuthConfig(mapOf("access_type" to "offline", "prompt" to "consent"))
        val url = AuthorizationCodeOAuthClient(config).use { it.buildAuthorizeUrl("state-1", listOf("scope-a")) }

        assertTrue(url.contains("access_type=offline"), url)
        assertTrue(url.contains("prompt=consent"), url)
    }

    @Test
    fun `buildAuthorizeUrl adds nothing extra when extraAuthorizeParams is empty`() {
        val url = AuthorizationCodeOAuthClient(testOAuthConfig()).use { it.buildAuthorizeUrl("state-1", listOf("scope-a")) }

        assertFalse(url.contains("access_type"))
        assertFalse(url.contains("prompt"))
        assertFalse(url.contains("code_challenge"))
    }

    @Test
    fun `MCP requires PKCE for authorization and exchange`() = runTest {
        AuthorizationCodeOAuthClient(mcpConfig, HttpClient(MockEngine { error("Unexpected exchange") })).use { client ->
            assertFailsWith<IllegalArgumentException> { client.buildAuthorizeUrl("state", emptyList()) }
            assertFailsWith<IllegalArgumentException> { client.exchangeCode("code") }
        }
    }

    @Test
    fun `token failures hide provider text and a server failure cannot revoke a grant`() = runTest {
        for ((status, body) in listOf(
            HttpStatusCode.BadRequest to """{"error":"private"}""",
            HttpStatusCode.BadGateway to """{"error":"invalid_grant","error_description":"private"}""",
            HttpStatusCode.BadGateway to """{"access_token":"private"}""",
            HttpStatusCode.OK to """{"access_token":"private","scope":""}""",
            HttpStatusCode.OK to "private",
        )) {
            val http = HttpClient(MockEngine { respond(body, status) })
            AuthorizationCodeOAuthClient(mcpConfig, http).use { client ->
                val error = assertFailsWith<SkillOAuthException> { client.refresh("refresh") }
                assertFalse(error.stackTraceToString().contains("private"))
                assertFalse(error is OAuthProviderErrorException && error.errorCode == "invalid_grant")
            }
        }
    }
}
