package ru.souz.skilloauth.impl

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import ru.souz.skilloauth.ApiCallReconnectRequired
import ru.souz.skilloauth.ApiCallRequest
import ru.souz.skilloauth.ApiCallResponse
import ru.souz.skilloauth.AuthorizationState
import ru.souz.skilloauth.SkillOAuthException
import ru.souz.skilloauth.SkillOAuthValidationException

class SkillOAuthFlowTest {
    private val crypto = SkillOAuthTokenCrypto(Base64.getEncoder().encodeToString(ByteArray(32)))
    private val config = testOAuthConfig(mapOf("access_type" to "offline"))
    private val request = ApiCallRequest("GET", "https://api.provider.example/resource")
    private val mcpProvider = testOAuthConfig(mcp = OAuthProviderCatalog.entries.single { it.name == "vkusvill" }.mcp)

    @Test
    fun `MCP links reuse encrypted PKCE per connection and reject replay and Skill access`() = runTest {
        val clock = MutableClock()
        val name = mcpProvider.name
        val endpoint = mcpProvider.mcp!!.endpoint
        skillOAuthTestDataSource(newSkillOAuthTestSchema("oauth_mcp_only")).use { source ->
            val pending = PostgresSkillOAuthPendingStateRepository(source)
            val now = clock.instant()
            pending.beginAuthorization("legacy", "user", "", name, emptyList(), now, now, now.plusSeconds(60))
            val engine = MockEngine { respond("""{"access_token":"access","refresh_token":"refresh","expires_in":120}""") }
            HttpClient(engine).use { http ->
                val gateway = gateway(PostgresSkillOAuthCredentialRepository(source), pending, http, clock, mcpProvider)
                assertEquals(CallbackResult.InvalidOrExpiredState, gateway.handleCallback("code", "legacy"))
                val first = gateway.mcpGrant("user", name, "one", endpoint)!!
                val other = gateway.mcpGrant("user", name, "two", endpoint)!!
                val link = first.authorizationUrl()
                val query = Url(link).parameters
                val state = query["state"]!!
                val denied = Url(other.authorizationUrl()).parameters
                assertNotEquals(query["code_challenge"], denied["code_challenge"])
                assertEquals(CallbackResult.Denied, gateway.handleCallback(null, denied["state"]!!))
                assertEquals(CallbackResult.InvalidOrExpiredState, gateway.handleCallback("code", denied["state"]!!))
                assertEquals(link, first.authorizationUrl())
                assertEquals("S256", query["code_challenge_method"])
                assertNull(query["code_verifier"])
                assertEquals(setOf("purchase_history.read", "offline_access"), query["scope"]!!.split(" ").toSet())
                val verifier = source.withConnection { connection ->
                    val sql = "select pkce_verifier_encrypted from skill_oauth_pending_states where state = ?"
                    connection.prepareStatement(sql).use {
                        it.setString(1, state)
                        it.executeQuery().use { rows ->
                            check(rows.next())
                            crypto.decrypt(rows.getString(1))
                        }
                    }
                }
                assertFalse(link.contains(verifier))
                val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
                assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(digest), query["code_challenge"])
                assertEquals(CallbackResult.Connected(name), gateway.handleCallback("code", state))
                for (provider in listOf(name, "mcp:$name:one:$endpoint")) {
                    assertFailsWith<SkillOAuthValidationException> { gateway.ensureAuthorized("user", provider, emptySet()) }
                    assertFailsWith<SkillOAuthValidationException> { gateway.call("user", provider, emptySet(), request) }
                }
                val expired = Url(other.authorizationUrl()).parameters["state"]!!
                clock.now = now.plusSeconds(601)
                assertEquals(CallbackResult.InvalidOrExpiredState, gateway.handleCallback("code", expired))
                val form = (engine.requestHistory.single().body as OutgoingContent.ByteArrayContent).bytes()
                assertEquals(verifier, parseQueryString(form.decodeToString())["code_verifier"])
            }
        }
    }

    @Test
    fun `MCP refresh keeps transient failures retryable and stops using revoked or reduced grants`() = runTest {
        val clock = MutableClock()
        val responses = ArrayDeque(listOf(
            """{"access_token":"only-access","expires_in":120}""" to HttpStatusCode.OK,
            """{"access_token":"access","refresh_token":"refresh","scope":"offline_access","expires_in":120}""" to HttpStatusCode.OK,
            """{"access_token":"first","refresh_token":"r1","expires_in":120}""" to HttpStatusCode.OK,
            """{"error":"server_error"}""" to HttpStatusCode.ServiceUnavailable,
            """{"error":"invalid_grant"}""" to HttpStatusCode.BadRequest,
            """{"access_token":"second","refresh_token":"r2","expires_in":120}""" to HttpStatusCode.OK,
            """{"access_token":"reduced","refresh_token":"r3","scope":"offline_access","expires_in":120}""" to HttpStatusCode.OK,
        ))
        val engine = MockEngine { request ->
            val form = parseQueryString((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
            assertEquals(form["grant_type"] == "authorization_code", "code_verifier" in form)
            assertNull(form["code_challenge"])
            val (body, status) = responses.removeFirst()
            respond(body, status)
        }
        skillOAuthTestDataSource(newSkillOAuthTestSchema("oauth_mcp_refresh")).use { source ->
            HttpClient(engine).use { http ->
                val credentials = PostgresSkillOAuthCredentialRepository(source)
                val gateway = gateway(credentials, PostgresSkillOAuthPendingStateRepository(source), http, clock, mcpProvider)
                val grant = gateway.mcpGrant("user", mcpProvider.name, "one", mcpProvider.mcp!!.endpoint)!!
                suspend fun connect() = gateway.handleCallback("code", Url(grant.authorizationUrl()).parameters["state"]!!)
                repeat(2) {
                    assertIs<CallbackResult.ExchangeFailed>(connect())
                    assertNull(grant.accessToken())
                }
                assertIs<CallbackResult.Connected>(connect())
                clock.now = clock.now.plusSeconds(60)
                assertFailsWith<SkillOAuthException> { grant.accessToken() }
                repeat(2) { assertNull(grant.accessToken()) }
                assertIs<CallbackResult.Connected>(connect())
                clock.now = clock.now.plusSeconds(120)
                repeat(2) { assertNull(grant.accessToken()) }
                assertTrue(responses.isEmpty())
            }
        }
    }

    @Test
    fun `optional response limit counts bytes and closes oversized unfinished streams`() = runTest {
        val openBody = ByteChannel(autoFlush = true)
        openBody.writeFully("12345".toByteArray())
        HttpClient(MockEngine { incoming ->
            respond(if (incoming.url.encodedPath == "/open") openBody else ByteReadChannel("€x".toByteArray()))
        }).use { http ->
            skillOAuthTestDataSource(newSkillOAuthTestSchema("oauth_body_limit")).use { source ->
                val clock = MutableClock()
                val credentials = PostgresSkillOAuthCredentialRepository(source)
                credentials.upsert(SkillOAuthCredential(
                    userId = "user", provider = config.name, accessTokenEncrypted = crypto.encrypt("access"),
                    refreshTokenEncrypted = null, grantedScopes = listOf("read"), expiresAt = null,
                    generation = 1, createdAt = clock.instant(), updatedAt = clock.instant(),
                ))
                val gateway = gateway(credentials, PostgresSkillOAuthPendingStateRepository(source), http, clock)
                for (limit in listOf(null, 4)) {
                    val response = gateway.call("user", config.name, setOf("read"), request.copy(maxResponseBytes = limit))
                    assertEquals("€x", assertIs<ApiCallResponse>(response).body)
                }
                val tooLarge = assertFailsWith<SkillOAuthException> {
                    gateway.call("user", config.name, setOf("read"), request.copy(maxResponseBytes = 3))
                }
                assertFalse(tooLarge is SkillOAuthValidationException)
                assertFailsWith<SkillOAuthException> {
                    gateway.call("user", config.name, setOf("read"), request.copy(url = "https://api.provider.example/open", maxResponseBytes = 4))
                }
                assertTrue(openBody.isClosedForRead)
            }
        }
    }

    @Test
    fun `credential writes remain durable when the datasource disables autocommit`() = runTest {
        skillOAuthTestDataSource(newSkillOAuthTestSchema("oauth_non_autocommit")).use { dataSource ->
            val transactionalDataSource = object : DataSource by dataSource {
                override fun getConnection() = dataSource.connection.apply { autoCommit = false }
            }
            val credentials = PostgresSkillOAuthCredentialRepository(transactionalDataSource)
            val now = MutableClock().instant()
            val stored = credentials.upsert(SkillOAuthCredential(
                userId = "user", provider = config.name, accessTokenEncrypted = crypto.encrypt("access"),
                refreshTokenEncrypted = null, grantedScopes = listOf("read"), expiresAt = null,
                generation = 1, createdAt = now, updatedAt = now,
            ))!!
            assertEquals(stored, credentials.find("user", config.name))
            credentials.delete("user", config.name)
            assertEquals(null, credentials.find("user", config.name))
        }
    }

    @Test
    fun `authorization callback and proactive refresh preserve the stored grant and forward the new token`() = runTest {
        for (rotateRefreshToken in listOf(false, true)) {
            val clock = MutableClock()
            val tokenRequests = mutableListOf<Map<String, String?>>()
            val authorizations = mutableListOf<String?>()
            HttpClient(MockEngine { request ->
                if (request.url.toString() == config.tokenEndpoint) {
                    val form = parseQueryString((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                    tokenRequests += form.names().associateWith { form[it] }
                    val response = if (form["grant_type"] == "authorization_code") {
                        """{"access_token":"access-1","refresh_token":"refresh-1","expires_in":120,"extra":"ignored"}"""
                    } else {
                        val refresh = if (rotateRefreshToken) "\"refresh_token\":\"refresh-2\"," else ""
                        """{"access_token":"access-2",${refresh}"expires_in":"3600","scope":" write   read "}"""
                    }
                    respond(response, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    authorizations += request.headers[HttpHeaders.Authorization]
                    respond("resource", HttpStatusCode.Accepted, headersOf("X-Provider", listOf("a", "b")))
                }
            }).use { httpClient ->
                skillOAuthTestDataSource(newSkillOAuthTestSchema("oauth_flow")).use { dataSource ->
                    val credentials = PostgresSkillOAuthCredentialRepository(dataSource)
                    val gateway = gateway(credentials, PostgresSkillOAuthPendingStateRepository(dataSource), httpClient, clock)
                    val authorization = assertIs<AuthorizationState.AuthorizationRequired>(
                        gateway.ensureAuthorized("user", config.name, setOf("read", "write"), false),
                    )
                    val query = Url(authorization.url).parameters
                    assertEquals(config.clientId, query["client_id"])
                    assertEquals(config.redirectUri, query["redirect_uri"])
                    assertEquals("read write", query["scope"])
                    assertEquals("offline", query["access_type"])
                    val state = query["state"]!!
                    assertEquals(32, Base64.getUrlDecoder().decode(state).size)
                    assertEquals(CallbackResult.Connected(config.name), gateway.handleCallback("code + &", state))
                    assertEquals(CallbackResult.InvalidOrExpiredState, gateway.handleCallback("code + &", state))
                    val original = credentials.find("user", config.name)!!
                    assertNotEquals("access-1", original.accessTokenEncrypted)
                    assertEquals("access-1", crypto.decrypt(original.accessTokenEncrypted))
                    assertEquals(listOf("read", "write"), original.grantedScopes)
                    assertEquals(clock.instant().plusSeconds(120), original.expiresAt)
                    assertEquals(AuthorizationState.Connected, gateway.ensureAuthorized("user", config.name, setOf("read"), false))

                    val response = assertIs<ApiCallResponse>(gateway.call("user", config.name, setOf("read"), request))
                    assertEquals(202, response.statusCode)
                    assertEquals("resource", response.body)
                    assertEquals("a, b", response.headers["X-Provider"])
                    assertEquals(1, tokenRequests.size)
                    clock.now = clock.now.plusSeconds(60)
                    assertIs<ApiCallResponse>(gateway.call("user", config.name, setOf("read"), request))

                    assertEquals<List<String?>>(listOf("OAuth access-1", "OAuth access-2"), authorizations)
                    assertEquals<List<Map<String, String?>>>(listOf(
                        mapOf("grant_type" to "authorization_code", "code" to "code + &", "client_id" to config.clientId,
                            "client_secret" to config.clientSecret, "redirect_uri" to config.redirectUri),
                        mapOf("grant_type" to "refresh_token", "refresh_token" to "refresh-1", "client_id" to config.clientId,
                            "client_secret" to config.clientSecret),
                    ), tokenRequests)
                    val refreshed = credentials.find("user", config.name)!!
                    assertEquals("access-2", crypto.decrypt(refreshed.accessTokenEncrypted))
                    assertEquals(if (rotateRefreshToken) "refresh-2" else "refresh-1", crypto.decrypt(refreshed.refreshTokenEncrypted!!))
                    assertEquals(listOf("write", "read"), refreshed.grantedScopes)
                    assertEquals(clock.instant().plusSeconds(3600), refreshed.expiresAt)
                    assertEquals(original.generation, refreshed.generation)
                    assertEquals(original.revision + 1, refreshed.revision)
                    assertEquals(original.createdAt, refreshed.createdAt)
                    assertEquals(clock.instant(), refreshed.updatedAt)
                }
            }
        }
    }

    @Test
    fun `only invalid grant clears refresh credentials and returns a reconnect link`() = runTest {
        for (error in listOf("invalid_grant", "invalid_client", "server_error", "temporarily_unavailable")) {
            val clock = MutableClock()
            HttpClient(MockEngine {
                respond("""{"error":"$error","error_description":"provider failure"}""", HttpStatusCode.BadRequest)
            }).use { httpClient ->
                skillOAuthTestDataSource(newSkillOAuthTestSchema("oauth_refresh_error")).use { dataSource ->
                    val credentials = PostgresSkillOAuthCredentialRepository(dataSource)
                    val original = credentials.upsert(SkillOAuthCredential(
                        userId = "user", provider = config.name, accessTokenEncrypted = crypto.encrypt("expired"),
                        refreshTokenEncrypted = crypto.encrypt("refresh"), grantedScopes = listOf("read", "write"),
                        expiresAt = clock.instant(), generation = 1, createdAt = clock.instant(), updatedAt = clock.instant(),
                    ))!!
                    val gateway = gateway(credentials, PostgresSkillOAuthPendingStateRepository(dataSource), httpClient, clock)
                    val message = "OAuth refresh for '${config.name}' failed ($error): OAuth token request failed: $error."
                    if (error == "invalid_grant") {
                        val outcome = assertIs<ApiCallReconnectRequired>(gateway.call("user", config.name, setOf("read"), request))
                        assertEquals("$message Open this link to reconnect, then retry: ${outcome.authorizationUrl}", outcome.message)
                        assertEquals("read write", Url(outcome.authorizationUrl).parameters["scope"])
                        assertEquals(original.copy(refreshTokenEncrypted = null, revision = original.revision + 1), credentials.find("user", config.name))
                        assertIs<AuthorizationState.AuthorizationRequired>(gateway.ensureAuthorized("user", config.name, setOf("read"), false))
                    } else {
                        val failure = assertFailsWith<SkillOAuthException> {
                            gateway.call("user", config.name, setOf("read"), request)
                        }
                        assertEquals(message, failure.message)
                        assertFalse(failure is ReconnectRequiredException)
                        assertFalse(failure is SkillOAuthValidationException)
                        assertEquals(original, credentials.find("user", config.name))
                        assertEquals(AuthorizationState.Connected, gateway.ensureAuthorized("user", config.name, setOf("read"), false))
                    }
                }
            }
        }
    }

    @Test
    fun `failed code exchange consumes the link without storing credentials`() = runTest {
        for ((body, reason) in listOf(
            """{"error":"invalid_grant","error_description":"bad code"}""" to "OAuth token request failed: invalid_grant",
            "{}" to "OAuth token request failed: unknown_error",
        )) {
            skillOAuthTestDataSource(newSkillOAuthTestSchema("oauth_failed_exchange")).use { dataSource ->
                HttpClient(MockEngine { respond(body, HttpStatusCode.BadRequest) }).use { httpClient ->
                    val credentials = PostgresSkillOAuthCredentialRepository(dataSource)
                    val gateway = gateway(credentials, PostgresSkillOAuthPendingStateRepository(dataSource), httpClient, MutableClock())
                    val authorization = assertIs<AuthorizationState.AuthorizationRequired>(gateway.ensureAuthorized("user", config.name, emptySet(), false))
                    val state = Url(authorization.url).parameters["state"]!!
                    assertEquals(null, Url(authorization.url).parameters["scope"])
                    assertEquals(CallbackResult.ExchangeFailed(reason), gateway.handleCallback("code", state))
                    assertEquals(null, credentials.find("user", config.name))
                    assertEquals(CallbackResult.InvalidOrExpiredState, gateway.handleCallback("code", state))
                }
            }
        }
    }

    private fun gateway(
        credentials: SkillOAuthCredentialRepository,
        pending: SkillOAuthPendingStateRepository,
        httpClient: HttpClient,
        clock: Clock,
        provider: AuthorizationCodeOAuthConfig = config,
    ) = SkillOAuthGatewayImpl(credentials, pending, crypto,
        mapOf(provider.name to AuthorizationCodeOAuthClient(provider, httpClient)), httpClient, clock)

    private class MutableClock(var now: Instant = Instant.parse("2026-01-01T00:00:00Z")) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)
    }
}
