package ru.souz.skilloauth.impl

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.charset
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import ru.souz.skilloauth.ApiCallOutcome
import ru.souz.skilloauth.ApiCallReconnectRequired
import ru.souz.skilloauth.ApiCallRequest
import ru.souz.skilloauth.ApiCallResponse
import ru.souz.skilloauth.AuthorizationState
import ru.souz.skilloauth.SkillOAuthException
import ru.souz.skilloauth.SkillOAuthGateway
import ru.souz.skilloauth.SkillOAuthValidationException

/** Only unrecoverable grants become reconnect outcomes; provider/configuration failures propagate. */
internal class ReconnectRequiredException(message: String) : SkillOAuthException(message)

/** Shared per-user/provider grants, encrypted persistence, and authorized calls to allowed HTTPS hosts. */
class SkillOAuthGatewayImpl(
    private val credentialRepository: SkillOAuthCredentialRepository,
    private val pendingStateRepository: SkillOAuthPendingStateRepository,
    private val crypto: SkillOAuthTokenCrypto,
    private val providers: Map<String, OAuthProviderClient>,
    private val httpClient: HttpClient = defaultSkillOAuthHttpClient(),
    private val clock: Clock = Clock.systemUTC(),
) : SkillOAuthGateway, AutoCloseable {

    override fun close() {
        runCatching { httpClient.close() }
    }

    /** Host-only binding. Looking it up neither starts consent nor reads credentials. */
    fun mcpGrant(userId: String, provider: String, serverId: String, endpoint: String): McpOAuthGrant? {
        val client = providers[provider] ?: return null
        val resource = client.mcp ?: return null
        if (endpoint != resource.endpoint || !endpoint.startsWith("https://") ||
            serverId.isBlank() || ':' in serverId || ':' in provider
        ) return null
        return McpOAuthGrant(userId, "mcp:$provider:$serverId:$endpoint", client, resource.scopes)
    }

    inner class McpOAuthGrant internal constructor(
        private val userId: String,
        private val key: String,
        private val client: OAuthProviderClient,
        private val scopes: Set<String>,
    ) {
        suspend fun authorizationUrl(): String = startAuthorization(userId, key, client, scopes)

        suspend fun accessToken(allowRefresh: Boolean = true): String? {
            val credential = credentialRepository.find(userId, key) ?: return null
            if (credential.refreshTokenEncrypted == null || !credential.grantedScopes.containsAll(scopes)) return null
            if (!allowRefresh) {
                if (credential.expiresAt?.isAfter(clock.instant()) == false) return null
                return crypto.decrypt(credential.accessTokenEncrypted)
            }
            return try {
                ensureFreshAccessToken(credential, client, scopes)
            } catch (_: ReconnectRequiredException) {
                null
            }
        }
    }

    override suspend fun ensureAuthorized(
        userId: String,
        provider: String,
        requiredScopes: Set<String>,
        force: Boolean,
    ): AuthorizationState {
        val providerClient = requireProviderClient(provider)
        val credential = credentialRepository.find(userId, provider)
        val granted = credential?.grantedScopes.orEmpty().toSet()
        if (!force && credential != null && isCredentialUsable(credential) && granted.containsAll(requiredScopes)) {
            return AuthorizationState.Connected
        }
        return AuthorizationState.AuthorizationRequired(
            startAuthorization(userId, provider, providerClient, granted + requiredScopes, force),
        )
    }

    override suspend fun call(
        userId: String,
        provider: String,
        requiredScopes: Set<String>,
        request: ApiCallRequest,
    ): ApiCallOutcome {
        request.maxResponseBytes?.let { require(it > 0) { "Response limit must be positive" } }
        val providerClient = requireProviderClient(provider)
        val credential = credentialRepository.find(userId, provider)
        val grantedScopes = credential?.grantedScopes.orEmpty().toSet()
        suspend fun reconnect(reason: String): ApiCallReconnectRequired {
            // Include existing grants even when durable requested-scope tracking has aged out.
            val url = startAuthorization(userId, provider, providerClient, grantedScopes + requiredScopes)
            return ApiCallReconnectRequired(url, "$reason Open this link to reconnect, then retry: $url")
        }

        if (credential == null) return reconnect("Not connected to '$provider'.")
        if (!isCredentialUsable(credential)) {
            return reconnect("The OAuth connection for '$provider' has expired and cannot be refreshed.")
        }
        val missingScopes = requiredScopes - grantedScopes
        if (missingScopes.isNotEmpty()) {
            return reconnect("Requires scopes not yet granted for '$provider': $missingScopes.")
        }
        requireAllowedApiUrl(providerClient, request.url)
        val accessToken = try {
            ensureFreshAccessToken(credential, providerClient, requiredScopes)
        } catch (e: ReconnectRequiredException) {
            return reconnect(e.message ?: "OAuth token refresh failed.")
        }
        val callerContentType = request.headers.entries
            .firstOrNull { (name, _) -> name.equals(HttpHeaders.ContentType, ignoreCase = true) }
            ?.value
        return httpClient.prepareRequest(request.url) {
            method = HttpMethod.parse(request.method.uppercase())
            request.headers.forEach { (name, value) ->
                if (!name.equals(HttpHeaders.Authorization, ignoreCase = true) &&
                    !name.equals(HttpHeaders.ContentType, ignoreCase = true)
                ) {
                    header(name, value)
                }
            }
            header(HttpHeaders.Authorization, "${providerClient.authorizationScheme} $accessToken")
            request.body?.let {
                // Ktor takes Content-Type from body metadata; a plain header does not override it.
                val contentType = callerContentType?.let(ContentType::parse) ?: ContentType.Application.Json
                setBody(TextContent(it, contentType))
            }
        }.execute { response ->
            val body = request.maxResponseBytes?.let { response.boundedBody(it) } ?: response.bodyAsText()
            ApiCallResponse(
                statusCode = response.status.value,
                body = body,
                headers = response.headers.entries().associate { (name, values) -> name to values.joinToString(", ") },
            )
        }
    }

    private suspend fun startAuthorization(
        userId: String,
        provider: String,
        providerClient: OAuthProviderClient,
        scopes: Set<String>,
        force: Boolean = false,
    ): String {
        val now = clock.instant()
        val pending = pendingStateRepository.beginAuthorization(
            state = randomValue(),
            userId = userId,
            // Retained schema audit column; the public contract shares credentials across skills.
            skillId = "",
            provider = provider,
            scopes = scopes.toList(),
            now = now,
            activeSince = now.minusSeconds(PENDING_STATE_TTL_SECONDS),
            expiresAt = now.plusSeconds(PENDING_STATE_TTL_SECONDS),
            reuseExisting = !force,
            pkceVerifierEncrypted = providerClient.mcp?.let { crypto.encrypt(randomValue()) },
        )
        // The repository atomically reuses a covering link or widens and supersedes it.
        val challenge = pending.pkceVerifierEncrypted?.let {
            val verifier = crypto.decrypt(it).toByteArray(Charsets.US_ASCII)
            urlEncoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier))
        }
        return providerClient.buildAuthorizeUrl(pending.state, pending.requestedScopes, challenge)
    }

    private fun requireAllowedApiUrl(providerClient: OAuthProviderClient, rawUrl: String) {
        val url = try {
            Url(rawUrl)
        } catch (_: Exception) {
            throw SkillOAuthValidationException("Invalid API URL: $rawUrl")
        }
        if (url.protocol != URLProtocol.HTTPS) {
            throw SkillOAuthValidationException("Only HTTPS API URLs are allowed, got: $rawUrl")
        }
        if (url.host !in providerClient.allowedApiHosts) {
            throw SkillOAuthValidationException(
                "Host '${url.host}' is not an allowed API host for this provider. " +
                    "Allowed hosts: ${providerClient.allowedApiHosts}"
            )
        }
    }

    /** Provider-triggered callback, kept outside the tool-facing [SkillOAuthGateway] contract. */
    internal suspend fun handleCallback(code: String?, state: String): CallbackResult {
        val pending = pendingStateRepository.consume(state, clock.instant())
            ?: return CallbackResult.InvalidOrExpiredState
        if (code.isNullOrBlank()) return CallbackResult.Denied
        val providerClient = callbackProvider(pending)
            ?: return CallbackResult.InvalidOrExpiredState
        val tokenResult = try {
            providerClient.exchangeCode(code, pending.pkceVerifierEncrypted?.let(crypto::decrypt))
        } catch (e: SkillOAuthException) {
            return CallbackResult.ExchangeFailed(e.message ?: "OAuth token exchange failed.")
        }
        val granted = tokenResult.scopes.ifEmpty { pending.requestedScopes }
        val mcp = providerClient.mcp
        if (mcp != null && (!granted.containsAll(mcp.scopes) || tokenResult.refreshToken == null)) {
            return CallbackResult.ExchangeFailed("The provider did not grant the required access and refresh permissions.")
        }
        val now = clock.instant()
        // A newer callback's generation wins even if this exchange completes later.
        val stored = credentialRepository.upsert(
            SkillOAuthCredential(
                userId = pending.userId,
                provider = pending.provider,
                accessTokenEncrypted = crypto.encrypt(tokenResult.accessToken),
                refreshTokenEncrypted = tokenResult.refreshToken?.let(crypto::encrypt),
                grantedScopes = granted,
                expiresAt = tokenResult.expiresInSeconds?.let { now.plusSeconds(it) },
                generation = pending.generation,
                createdAt = now,
                updatedAt = now,
            )
        )
        if (mcp != null && stored == null) return CallbackResult.InvalidOrExpiredState
        return CallbackResult.Connected(providerClient.name)
    }

    private fun callbackProvider(pending: SkillOAuthPendingState): OAuthProviderClient? {
        if (!pending.provider.startsWith("mcp:")) {
            return providers[pending.provider]?.takeIf { it.mcp == null && pending.pkceVerifierEncrypted == null }
        }
        // Only the last component (the exact resource URL) may contain colons.
        val parts = pending.provider.split(':', limit = 4)
        if (parts.size != 4 || pending.pkceVerifierEncrypted == null) return null
        val (_, provider, serverId, endpoint) = parts
        if (mcpGrant(pending.userId, provider, serverId, endpoint) == null) return null
        return providers[provider]
    }

    /** Connection checks use actual expiry; only proactive refresh applies the safety margin. */
    private fun isCredentialUsable(credential: SkillOAuthCredential): Boolean =
        credential.expiresAt?.isAfter(clock.instant()) != false || credential.refreshTokenEncrypted != null

    private suspend fun ensureFreshAccessToken(
        credential: SkillOAuthCredential,
        providerClient: OAuthProviderClient,
        requiredScopes: Set<String>,
    ): String {
        val expiresAt = credential.expiresAt
        val refreshTokenEncrypted = credential.refreshTokenEncrypted
        // Without a refresh token, continue using the access token until its actual expiry.
        val margin = if (refreshTokenEncrypted == null) 0L else EXPIRY_SAFETY_MARGIN_SECONDS
        if (expiresAt == null || expiresAt.isAfter(clock.instant().plusSeconds(margin))) {
            return crypto.decrypt(credential.accessTokenEncrypted)
        }
        val refreshToken = refreshTokenEncrypted
            ?: throw ReconnectRequiredException(
                "OAuth access token for '${credential.provider}' has expired and no refresh token is available."
            )
        var revoked: String? = null
        val stored = credentialRepository.refreshIfCurrent(credential) {
            val refreshed = try {
                providerClient.refresh(crypto.decrypt(refreshToken))
            } catch (e: OAuthProviderErrorException) {
                val reason = "OAuth refresh for '${providerClient.name}' failed (${e.errorCode}): ${e.message}."
                if (e.errorCode != "invalid_grant") throw SkillOAuthException(reason)
                revoked = reason
                return@refreshIfCurrent credential.copy(refreshTokenEncrypted = null)
            }
            val now = clock.instant()
            credential.copy(
                accessTokenEncrypted = crypto.encrypt(refreshed.accessToken),
                refreshTokenEncrypted = refreshed.refreshToken?.let(crypto::encrypt)
                    ?: credential.refreshTokenEncrypted,
                grantedScopes = refreshed.scopes.ifEmpty { credential.grantedScopes },
                expiresAt = refreshed.expiresInSeconds?.let { now.plusSeconds(it) },
                updatedAt = now,
            )
        }
        if (stored == null || !stored.grantedScopes.containsAll(requiredScopes) ||
            stored.expiresAt?.isAfter(clock.instant()) == false ||
            (stored.refreshTokenEncrypted == null && (revoked != null || providerClient.mcp != null))
        ) {
            throw ReconnectRequiredException(revoked ?: "OAuth authorization required.")
        }
        return crypto.decrypt(stored.accessTokenEncrypted)
    }

    private fun requireProviderClient(provider: String): OAuthProviderClient =
        providers[provider]?.takeIf { it.mcp == null && !provider.startsWith("mcp:") }
            ?: throw SkillOAuthValidationException("Unsupported Skill OAuth provider: '$provider'.")

    private companion object {
        const val PENDING_STATE_TTL_SECONDS = 600L
        const val EXPIRY_SAFETY_MARGIN_SECONDS = 60L
        const val STATE_BYTES = 32
        val secureRandom = SecureRandom()
        val urlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
        fun randomValue(): String = urlEncoder.encodeToString(ByteArray(STATE_BYTES).also(secureRandom::nextBytes))
    }
}

private suspend fun HttpResponse.boundedBody(limit: Int): String {
    val channel = bodyAsChannel()
    val buffer = ByteArray(8192)
    val output = ByteArrayOutputStream(minOf(limit, buffer.size))
    while (true) {
        val count = channel.readAvailable(buffer)
        if (count < 0) break
        if (count > limit - output.size()) throw SkillOAuthException("OAuth response exceeds $limit bytes")
        output.write(buffer, 0, count)
    }
    return output.toString(charset() ?: Charsets.UTF_8)
}

internal sealed interface CallbackResult {
    data class Connected(val provider: String) : CallbackResult
    data object InvalidOrExpiredState : CallbackResult
    data object Denied : CallbackResult
    data class ExchangeFailed(val reason: String) : CallbackResult
}
