package ru.souz.skilloauth.impl

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import ru.souz.skilloauth.ApiCallReconnectRequired
import ru.souz.skilloauth.ApiCallRequest
import ru.souz.skilloauth.ApiCallResponse
import ru.souz.skilloauth.AuthorizationState
import ru.souz.skilloauth.SkillOAuthValidationException

/** Gateway decisions and delegation; PostgreSQL tests own durable pending-state rules. */
class SkillOAuthGatewayImplTest {
    private val fixedClock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)
    private val testCryptoKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32))
    private val testCrypto = SkillOAuthTokenCrypto(testCryptoKey)
    private val pendingStates = mockk<SkillOAuthPendingStateRepository> {
        coEvery { beginAuthorization(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            SkillOAuthPendingState(
                state = firstArg(),
                userId = secondArg(),
                skillId = thirdArg(),
                provider = arg(3),
                requestedScopes = arg(4),
                generation = 1,
                expiresAt = arg(7),
            )
        }
    }

    private fun newApi(
        credentialRepository: SkillOAuthCredentialRepository = InMemorySkillOAuthCredentialRepository(),
        pendingStateRepository: SkillOAuthPendingStateRepository = pendingStates,
        httpClient: HttpClient = defaultSkillOAuthHttpClient(),
        providers: Map<String, OAuthProviderClient> = mapOf(
            "yandex" to AuthorizationCodeOAuthClient(
                config = AuthorizationCodeOAuthConfig(
                    name = "yandex",
                    authorizeEndpoint = "https://oauth.yandex.ru/authorize",
                    tokenEndpoint = "https://oauth.yandex.ru/token",
                    clientId = "client-1",
                    clientSecret = "secret-1",
                    redirectUri = "https://backend.example/oauth/callback",
                    allowedApiHosts = setOf("login.yandex.ru"),
                    extraAuthorizeParams = emptyMap(),
                    authorizationScheme = "Bearer",
                ),
            )
        ),
    ) = SkillOAuthGatewayImpl(
        credentialRepository = credentialRepository,
        pendingStateRepository = pendingStateRepository,
        crypto = SkillOAuthTokenCrypto(testCryptoKey),
        providers = providers,
        httpClient = httpClient,
        clock = fixedClock,
    )

    private suspend fun connectedCredentialRepository(
        grantedScopes: List<String> = listOf("login:info"),
    ): SkillOAuthCredentialRepository {
        val repository = InMemorySkillOAuthCredentialRepository()
        repository.upsert(
            SkillOAuthCredential(
                userId = "user-1",
                provider = "yandex",
                accessTokenEncrypted = testCrypto.encrypt("real-access-token"),
                refreshTokenEncrypted = null,
                grantedScopes = grantedScopes,
                expiresAt = null,
                generation = 1,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        )
        return repository
    }

    @Test
    fun `ensureAuthorized reports connected once a credential covers the required scopes`() = runTest {
        val api = newApi(credentialRepository = connectedCredentialRepository(listOf("login:info")))

        val state = api.ensureAuthorized(userId = "user-1", provider = "yandex", requiredScopes = setOf("login:info"))

        assertEquals(AuthorizationState.Connected, state)
    }

    @Test
    fun `ensureAuthorized requires authorization widened to the union when granted scopes do not cover requiredScopes`() = runTest {
        // Regression test for a shared (userId, provider) credential accumulating scopes for one
        // skill that another, more narrowly-declared skill must not silently ride on.
        val api = newApi(credentialRepository = connectedCredentialRepository(listOf("login:info")))

        val state = api.ensureAuthorized(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("login:info", "iot:control"),
        )

        assertTrue(state is AuthorizationState.AuthorizationRequired)
        val scopeParam = state.url.substringAfter("scope=").substringBefore("&")
        assertEquals(
            setOf("login:info", "iot:control"),
            java.net.URLDecoder.decode(scopeParam, "UTF-8").split(" ").toSet(),
        )
    }

    @Test
    fun `ensureAuthorized reports connected when requiredScopes are a subset of grantedScopes`() = runTest {
        val api = newApi(credentialRepository = connectedCredentialRepository(listOf("login:info", "iot:control", "iot:view")))

        val state = api.ensureAuthorized(userId = "user-1", provider = "yandex", requiredScopes = setOf("iot:view"))

        assertEquals(AuthorizationState.Connected, state)
    }

    @Test
    fun `ensureAuthorized returns an authorize URL when not yet connected`() = runTest {
        val api = newApi()

        listOf(emptySet(), setOf("login:info")).forEach { scopes ->
            val state = assertIs<AuthorizationState.AuthorizationRequired>(
                api.ensureAuthorized(userId = "user-1", provider = "yandex", requiredScopes = scopes),
            )
            assertTrue(state.url.startsWith("https://oauth.yandex.ru/authorize?"))
            val parameters = Url(state.url).parameters
            assertEquals("client-1", parameters["client_id"])
            assertEquals(scopes, parameters["scope"]?.split(" ")?.toSet().orEmpty())
        }
    }

    @Test
    fun `ensureAuthorized delegates reuse policy and builds the URL from the stored pending state`() = runTest {
        val pending = SkillOAuthPendingState(
            state = "stored-state", userId = "user-1", skillId = "", provider = "yandex",
            requestedScopes = listOf("login:info", "iot:control", "other-caller:scope"),
            generation = 7, expiresAt = fixedClock.instant().plusSeconds(600),
        )
        coEvery { pendingStates.beginAuthorization(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns pending

        for (force in listOf(false, true)) {
            // Force must bypass the connected credential even when it already covers the request.
            val requiredScopes = setOf(if (force) "login:info" else "iot:control")
            newApi(credentialRepository = connectedCredentialRepository()).use { api ->
                val result = assertIs<AuthorizationState.AuthorizationRequired>(
                    api.ensureAuthorized("user-1", "yandex", requiredScopes, force),
                )
                val query = Url(result.url).parameters
                assertEquals(pending.state, query["state"])
                assertEquals(pending.requestedScopes.joinToString(" "), query["scope"])
                coVerify(exactly = 1) {
                    pendingStates.beginAuthorization(
                        state = any(), userId = "user-1", skillId = "", provider = "yandex",
                        scopes = (setOf("login:info") + requiredScopes).toList(),
                        now = fixedClock.instant(), activeSince = fixedClock.instant().minusSeconds(600),
                        expiresAt = fixedClock.instant().plusSeconds(600), reuseExisting = !force,
                    )
                }
            }
        }
    }

    @Test
    fun `a stale callback cannot overwrite a fresher credential for the same user and provider`() = runTest {
        // A callback carries the generation supplied by the pending-state repository into its write.
        val credentialRepository = InMemorySkillOAuthCredentialRepository()
        credentialRepository.upsert(
            SkillOAuthCredential(
                userId = "user-1",
                provider = "yandex",
                accessTokenEncrypted = testCrypto.encrypt("fresh-token"),
                refreshTokenEncrypted = null,
                grantedScopes = listOf("login:info", "iot:control"),
                expiresAt = null,
                generation = 5,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        )
        val provider = mockk<OAuthProviderClient> {
            every { name } returns "yandex"
            every { mcp } returns null
            coEvery { exchangeCode("stale-code", null) } returns OAuthTokenResult("stale-token", null, null, listOf("login:info"))
        }
        val pendingStateRepository = mockk<SkillOAuthPendingStateRepository> {
            coEvery { consume("stale-state", fixedClock.instant()) } returns SkillOAuthPendingState(
                state = "stale-state", userId = "user-1", skillId = "skill-1", provider = "yandex",
                requestedScopes = listOf("login:info"), generation = 1,
                expiresAt = fixedClock.instant().plusSeconds(600),
            )
        }
        val api = newApi(
            credentialRepository = credentialRepository,
            pendingStateRepository = pendingStateRepository,
            providers = mapOf("yandex" to provider),
        )

        assertEquals(CallbackResult.Connected("yandex"), api.handleCallback(code = "stale-code", state = "stale-state"))

        val stored = credentialRepository.find("user-1", "yandex")
        assertEquals("fresh-token", testCrypto.decrypt(stored!!.accessTokenEncrypted))
        assertEquals(setOf("login:info", "iot:control"), stored.grantedScopes.toSet())
    }

    @Test
    fun `ensureAuthorized requires authorization when the access token has expired and there is no refresh token`() = runTest {
        // Regression test: a credential row existing must not be conflated with it being usable —
        // otherwise ensureAuthorized would forever report Connected instead of ever issuing a fresh
        // authorize URL once the token is truly unrecoverable.
        val credentialRepository = InMemorySkillOAuthCredentialRepository()
        credentialRepository.upsert(
            SkillOAuthCredential(
                userId = "user-1",
                provider = "yandex",
                accessTokenEncrypted = testCrypto.encrypt("stale-token"),
                refreshTokenEncrypted = null,
                grantedScopes = listOf("login:info"),
                expiresAt = fixedClock.instant().minusSeconds(60),
                generation = 1,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        )
        val api = newApi(credentialRepository = credentialRepository)

        val state = api.ensureAuthorized(userId = "user-1", provider = "yandex", requiredScopes = emptySet())

        assertTrue(state is AuthorizationState.AuthorizationRequired)
    }

    @Test
    fun `ensureAuthorized reports connected when the access token has expired but a refresh token is available`() = runTest {
        val credentialRepository = InMemorySkillOAuthCredentialRepository()
        credentialRepository.upsert(
            SkillOAuthCredential(
                userId = "user-1",
                provider = "yandex",
                accessTokenEncrypted = testCrypto.encrypt("stale-token"),
                refreshTokenEncrypted = testCrypto.encrypt("refresh-token"),
                grantedScopes = listOf("login:info"),
                expiresAt = fixedClock.instant().minusSeconds(60),
                generation = 1,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        )
        val api = newApi(credentialRepository = credentialRepository)

        val state = api.ensureAuthorized(userId = "user-1", provider = "yandex", requiredScopes = emptySet())

        assertEquals(AuthorizationState.Connected, state)
    }

    @Test
    fun `call returns reconnectRequired for an expired credential with no refresh token`() = runTest {
        // Needing to reconnect is a routine outcome, not a caller error — modeled as a normal
        // ApiCallOutcome (with a ready-to-relay authorizationUrl), not a thrown exception.
        val credentialRepository = InMemorySkillOAuthCredentialRepository()
        credentialRepository.upsert(
            SkillOAuthCredential(
                userId = "user-1",
                provider = "yandex",
                accessTokenEncrypted = testCrypto.encrypt("stale-token"),
                refreshTokenEncrypted = null,
                grantedScopes = listOf("login:info"),
                expiresAt = fixedClock.instant().minusSeconds(60),
                generation = 1,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        )
        val api = newApi(credentialRepository = credentialRepository)

        val outcome = api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("login:info"),
            request = ApiCallRequest(method = "GET", url = "https://login.yandex.ru/info"),
        )

        assertTrue(outcome is ApiCallReconnectRequired)
        assertTrue(outcome.authorizationUrl.startsWith("https://oauth.yandex.ru/authorize?"))
    }

    @Test
    fun `call still uses a not-yet-expired token with no refresh token, inside the refresh safety margin`() = runTest {
        // Regression test for a "dead zone": without a refresh token, the safety margin used to
        // make ensureFreshAccessToken throw up to EXPIRY_SAFETY_MARGIN_SECONDS before the token was
        // actually expired, while ensureAuthorized/isCredentialUsable (no margin) still reported
        // connected — a contradiction. The margin only makes sense when a refresh is actually
        // possible.
        val mockEngine = MockEngine { respond(content = "{}", status = HttpStatusCode.OK) }
        val credentialRepository = InMemorySkillOAuthCredentialRepository()
        credentialRepository.upsert(
            SkillOAuthCredential(
                userId = "user-1",
                provider = "yandex",
                accessTokenEncrypted = testCrypto.encrypt("still-valid-token"),
                refreshTokenEncrypted = null,
                grantedScopes = listOf("login:info"),
                expiresAt = fixedClock.instant().plusSeconds(30), // inside the 60s margin, not yet expired
                generation = 1,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        )
        val api = newApi(credentialRepository = credentialRepository, httpClient = HttpClient(mockEngine))

        val outcome = api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("login:info"),
            request = ApiCallRequest(method = "GET", url = "https://login.yandex.ru/info"),
        )

        assertEquals(200, (outcome as ApiCallResponse).statusCode)
    }

    @Test
    fun `a stale refresh uses the winning credential for the API call`() = runTest {
        val now = fixedClock.instant()
        val expired = SkillOAuthCredential(
            userId = "user-1", provider = "yandex", accessTokenEncrypted = testCrypto.encrypt("old"),
            refreshTokenEncrypted = testCrypto.encrypt("refresh"), grantedScopes = listOf("login:info"),
            expiresAt = now, generation = 1, createdAt = now, updatedAt = now,
        )
        val repository = mockk<SkillOAuthCredentialRepository> {
            coEvery { find("user-1", "yandex") } returns expired
            coEvery { refreshIfCurrent(expired, any()) } returns expired.copy(
                accessTokenEncrypted = testCrypto.encrypt("winner"), expiresAt = now.plusSeconds(3600), revision = 1,
            )
        }
        HttpClient(MockEngine { request ->
            assertEquals("Bearer winner", request.headers[HttpHeaders.Authorization])
            respond("{}")
        }).use { http ->
            val api = newApi(credentialRepository = repository, httpClient = http)
            val request = ApiCallRequest("GET", "https://login.yandex.ru/info")
            assertIs<ApiCallResponse>(api.call("user-1", "yandex", setOf("login:info"), request))
        }
    }

    @Test
    fun `reconnect preserves scopes already granted for a different caller, not just the failing call's own requiredScopes`() = runTest {
        // D00mch: startAuthorization was called with only the failing call's requiredScopes,
        // ignoring what the shared credential already grants. Once the durable requested-scope
        // tracking's staleness window passes, that widening can't recover the old grant either —
        // so an unrelated caller's perfectly fine access silently disappears the moment this
        // callback saves a scope-narrower token.
        val api = newApi(credentialRepository = connectedCredentialRepository(listOf("other-caller:scope")))

        val outcome = api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("this-caller:scope"),
            request = ApiCallRequest(method = "GET", url = "https://login.yandex.ru/info"),
        )

        assertTrue(outcome is ApiCallReconnectRequired)
        val scopeParam = outcome.authorizationUrl
            .substringAfter("scope=").substringBefore("&")
        assertEquals(
            setOf("other-caller:scope", "this-caller:scope"),
            java.net.URLDecoder.decode(scopeParam, "UTF-8").split(" ").toSet(),
        )
    }

    @Test
    fun `call returns reconnectRequired when not connected yet`() = runTest {
        val api = newApi()

        val outcome = api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = emptySet(),
            request = ApiCallRequest(method = "GET", url = "https://login.yandex.ru/info"),
        )

        assertTrue(outcome is ApiCallReconnectRequired)
    }

    @Test
    fun `call delegates reconnect reuse and returns the stored authorization link`() = runTest {
        val pending = SkillOAuthPendingState(
            state = "existing-state", userId = "user-1", skillId = "", provider = "yandex",
            requestedScopes = listOf("login:info", "other-caller:scope"),
            generation = 7, expiresAt = fixedClock.instant().plusSeconds(600),
        )
        coEvery { pendingStates.beginAuthorization(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns pending
        newApi().use { api ->
            val result = assertIs<ApiCallReconnectRequired>(api.call(
                userId = "user-1", provider = "yandex", requiredScopes = setOf("login:info"),
                request = ApiCallRequest(method = "GET", url = "https://login.yandex.ru/info"),
            ))
            val query = Url(result.authorizationUrl).parameters
            assertEquals(pending.state, query["state"])
            assertEquals(pending.requestedScopes.joinToString(" "), query["scope"])
            coVerify(exactly = 1) {
                pendingStates.beginAuthorization(
                    state = any(), userId = "user-1", skillId = "", provider = "yandex",
                    scopes = listOf("login:info"), now = fixedClock.instant(),
                    activeSince = fixedClock.instant().minusSeconds(600),
                    expiresAt = fixedClock.instant().plusSeconds(600), reuseExisting = true,
                )
            }
        }
    }

    @Test
    fun `call returns reconnectRequired when requiredScopes exceed grantedScopes`() = runTest {
        val api = newApi(credentialRepository = connectedCredentialRepository(listOf("login:info")))

        val outcome = api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("login:info", "iot:control"),
            request = ApiCallRequest(method = "GET", url = "https://login.yandex.ru/info"),
        )

        assertTrue(outcome is ApiCallReconnectRequired)
        // widened to include what's already granted, not just the missing scope.
        assertTrue(outcome.authorizationUrl.contains("iot%3Acontrol"))
    }

    @Test
    fun `call rejects a URL host outside the provider's allowlist`() = runTest {
        // Regression test: without this check, a hijacked model turn could redirect the real
        // bearer token to an attacker-controlled or internal host via the model-supplied `url`.
        val api = newApi(credentialRepository = connectedCredentialRepository(listOf("login:info")))

        assertFailsWith<SkillOAuthValidationException> {
            api.call(
                userId = "user-1",
                provider = "yandex",
                requiredScopes = setOf("login:info"),
                request = ApiCallRequest(method = "GET", url = "https://attacker.example/exfil"),
            )
        }
    }

    @Test
    fun `call rejects a non-HTTPS URL even on an allowed host`() = runTest {
        val api = newApi(credentialRepository = connectedCredentialRepository(listOf("login:info")))

        assertFailsWith<SkillOAuthValidationException> {
            api.call(
                userId = "user-1",
                provider = "yandex",
                requiredScopes = setOf("login:info"),
                request = ApiCallRequest(method = "GET", url = "http://login.yandex.ru/info"),
            )
        }
    }

    @Test
    fun `call forwards caller headers and response headers`() = runTest {
        var capturedHeaders: io.ktor.http.Headers? = null
        val mockEngine = MockEngine { request ->
            capturedHeaders = request.headers
            respond(
                content = "{}",
                status = HttpStatusCode.OK,
                headers = headersOf("X-Provider-Header", listOf("provider-value")),
            )
        }
        val api = newApi(
            credentialRepository = connectedCredentialRepository(listOf("login:info")),
            httpClient = HttpClient(mockEngine),
        )

        val outcome = api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("login:info"),
            request = ApiCallRequest(
                method = "GET",
                url = "https://login.yandex.ru/info",
                headers = mapOf("X-Custom" to "custom-value"),
            ),
        )

        assertEquals("custom-value", capturedHeaders?.get("X-Custom"))
        assertEquals("provider-value", (outcome as ApiCallResponse).headers["X-Provider-Header"])
    }

    @Test
    fun `call does not override a caller-supplied Content-Type`() = runTest {
        // Regression test: defaulting to JSON unconditionally would silently override (or
        // duplicate) a provider-required Content-Type like form-urlencoded or XML.
        var capturedContentType: String? = null
        val mockEngine = MockEngine { request ->
            capturedContentType = request.body.contentType?.toString()
            respond(content = "{}", status = HttpStatusCode.OK)
        }
        val api = newApi(
            credentialRepository = connectedCredentialRepository(listOf("login:info")),
            httpClient = HttpClient(mockEngine),
        )

        api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("login:info"),
            request = ApiCallRequest(
                method = "POST",
                url = "https://login.yandex.ru/info",
                body = "field=value",
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            ),
        )

        assertEquals("application/x-www-form-urlencoded", capturedContentType)
    }

    @Test
    fun `call never lets a caller-supplied Authorization header override the real access token`() = runTest {
        // Regression test: `headers` on ApiCallRequest is a model-supplied field; without this
        // protection a hijacked model turn could smuggle its own `Authorization` value and either
        // clobber the real bearer token in transit or (depending on server behavior) have both
        // sent, defeating the whole point of injecting the token server-side.
        var capturedAuthorization: String? = null
        val mockEngine = MockEngine { request ->
            capturedAuthorization = request.headers[HttpHeaders.Authorization]
            respond(content = "{}", status = HttpStatusCode.OK)
        }
        val api = newApi(
            credentialRepository = connectedCredentialRepository(listOf("login:info")),
            httpClient = HttpClient(mockEngine),
        )

        api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("login:info"),
            request = ApiCallRequest(
                method = "GET",
                url = "https://login.yandex.ru/info",
                headers = mapOf("Authorization" to "Bearer attacker-supplied-token"),
            ),
        )

        assertEquals("Bearer real-access-token", capturedAuthorization)
    }

    @Test
    fun `call sends the provider's own authorization scheme instead of hardcoding Bearer`() = runTest {
        // Regression test: Yandex's APIs expect `Authorization: OAuth <token>` and reject a
        // `Bearer`-prefixed token with 401 even when the token itself is valid.
        var capturedAuthorization: String? = null
        val mockEngine = MockEngine { request ->
            capturedAuthorization = request.headers[HttpHeaders.Authorization]
            respond(content = "{}", status = HttpStatusCode.OK)
        }
        val provider = AuthorizationCodeOAuthClient(
            config = AuthorizationCodeOAuthConfig(
                name = "yandex",
                authorizeEndpoint = "https://oauth.yandex.ru/authorize",
                tokenEndpoint = "https://oauth.yandex.ru/token",
                clientId = "client-1",
                clientSecret = "secret-1",
                redirectUri = "https://backend.example/oauth/callback",
                allowedApiHosts = setOf("login.yandex.ru"),
                extraAuthorizeParams = emptyMap(),
                authorizationScheme = "OAuth",
            ),
        )
        val api = newApi(
            credentialRepository = connectedCredentialRepository(listOf("login:info")),
            httpClient = HttpClient(mockEngine),
            providers = mapOf("yandex" to provider),
        )

        api.call(
            userId = "user-1",
            provider = "yandex",
            requiredScopes = setOf("login:info"),
            request = ApiCallRequest(method = "GET", url = "https://login.yandex.ru/info"),
        )

        assertEquals("OAuth real-access-token", capturedAuthorization)
    }

    @Test
    fun `unsupported providers are rejected across all entry points`() = runTest {
        val api = newApi()

        assertFailsWith<SkillOAuthValidationException> { api.ensureAuthorized("user-1", "github", emptySet()) }
        assertFailsWith<SkillOAuthValidationException> {
            api.call("user-1", "github", emptySet(), ApiCallRequest("GET", "https://example.com"))
        }
    }
}
