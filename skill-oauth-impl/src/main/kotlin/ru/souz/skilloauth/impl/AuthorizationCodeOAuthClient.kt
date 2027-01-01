package ru.souz.skilloauth.impl

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import ru.souz.skilloauth.SkillOAuthException

/** Provider endpoints and registered-app credentials, supplied by the host. */
class AuthorizationCodeOAuthConfig(
    val name: String,
    val authorizeEndpoint: String,
    val tokenEndpoint: String,
    val clientId: String,
    val clientSecret: String,
    val redirectUri: String,
    /** Exact hosts allowed to receive this provider's access token. */
    val allowedApiHosts: Set<String>,
    /** Fixed authorize parameters, such as Google's offline-access and consent options. */
    val extraAuthorizeParams: Map<String, String>,
    val authorizationScheme: String,
    val mcp: McpOAuthConfig? = null,
)

/** RFC 6749 authorization-code and refresh grants using form requests and JSON responses. */
class AuthorizationCodeOAuthClient(
    private val config: AuthorizationCodeOAuthConfig,
    private val httpClient: HttpClient = defaultSkillOAuthHttpClient(),
) : OAuthProviderClient, AutoCloseable {
    override val name: String = config.name
    override val allowedApiHosts: Set<String> = config.allowedApiHosts
    override val authorizationScheme: String = config.authorizationScheme
    override val mcp: McpOAuthConfig? = config.mcp

    override fun close() {
        runCatching { httpClient.close() }
    }

    override fun buildAuthorizeUrl(state: String, scopes: List<String>, codeChallenge: String?): String {
        require(mcp == null || !codeChallenge.isNullOrBlank()) { "MCP authorization requires PKCE." }
        val query = buildString {
            append("response_type=code")
            append("&client_id=${config.clientId.encodeURLParameter()}")
            append("&redirect_uri=${config.redirectUri.encodeURLParameter()}")
            append("&state=${state.encodeURLParameter()}")
            if (codeChallenge != null) {
                append("&code_challenge_method=S256&code_challenge=${codeChallenge.encodeURLParameter()}")
            }
            if (scopes.isNotEmpty()) {
                append("&scope=${scopes.joinToString(" ").encodeURLParameter()}")
            }
            config.extraAuthorizeParams.forEach { (key, value) ->
                append("&${key.encodeURLParameter()}=${value.encodeURLParameter()}")
            }
        }
        return "${config.authorizeEndpoint}?$query"
    }

    override suspend fun exchangeCode(code: String, codeVerifier: String?): OAuthTokenResult = requestToken("authorization_code") {
        require(mcp == null || !codeVerifier.isNullOrBlank()) { "MCP code exchange requires PKCE." }
        append("code", code)
        append("redirect_uri", config.redirectUri)
        codeVerifier?.let { append("code_verifier", it) }
    }

    override suspend fun refresh(refreshToken: String): OAuthTokenResult = requestToken("refresh_token") {
        append("refresh_token", refreshToken)
    }

    private suspend fun requestToken(grantType: String, grantParameters: ParametersBuilder.() -> Unit): OAuthTokenResult {
        val form = Parameters.build {
            append("grant_type", grantType)
            append("client_id", config.clientId)
            append("client_secret", config.clientSecret)
            grantParameters()
        }
        val (status, parsed) = try {
            val response = httpClient.submitForm(url = config.tokenEndpoint, formParameters = form)
            response.status to requireNotNull(tokenReader.readValue<OAuthTokenResponse>(response.bodyAsText()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Transport and parser exceptions can include the request or the raw provider response.
            throw SkillOAuthException("OAuth token request failed.")
        }
        val accessToken = parsed.access_token
        if (!status.isSuccess() || parsed.error != null || accessToken.isNullOrBlank() ||
            (mcp != null && parsed.scope?.isBlank() == true)
        ) {
            // Never revoke a grant based on a redirect or server failure, even if its body resembles OAuth.
            val code = parsed.error?.takeIf {
                it in knownErrors && (it != "invalid_grant" || status == HttpStatusCode.BadRequest)
            } ?: "unknown_error"
            throw OAuthProviderErrorException(code, "OAuth token request failed: $code")
        }
        return OAuthTokenResult(
            accessToken = accessToken,
            refreshToken = parsed.refresh_token?.takeIf(String::isNotBlank),
            expiresInSeconds = parsed.expires_in,
            scopes = parsed.scope?.split(" ")?.filter(String::isNotBlank) ?: emptyList(),
        )
    }

    private companion object {
        val knownErrors = setOf(
            "invalid_request", "invalid_client", "invalid_grant", "unauthorized_client",
            "unsupported_grant_type", "invalid_scope", "server_error", "temporarily_unavailable",
        )
        // ObjectReader is immutable and thread-safe; all providers share its cached deserializer.
        val tokenReader = jacksonObjectMapper().readerFor(OAuthTokenResponse::class.java)
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
private data class OAuthTokenResponse(
    val access_token: String? = null,
    val refresh_token: String? = null,
    val expires_in: Long? = null,
    val scope: String? = null,
    val error: String? = null,
)
