package ru.souz.service.microsoft

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.souz.tool.BadInputException
import ru.souz.ui.host.MicrosoftAccountStatus
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

@EnabledOnOs(OS.WINDOWS)
class MicrosoftAccountTest {
    @Test
    fun `callback binds to the pending sign-in and the protected cache can refresh after restart`(@TempDir state: Path) = runTest {
        val http = HttpClient.newHttpClient()
        GraphFixture { request ->
            if (request.path != "/token") {
                404 to ""
            } else {
                200 to """{"access_token":"fixture-access","refresh_token":"fixture-refresh","expires_in":3600}"""
            }
        }.use { fixture ->
            var challenge = ""
            val clientId = "5a6349b9-a2e3-44dc-8d25-381d70af6b49"
            val account = MicrosoftAccount(clientId, state, http, browse = { uri ->
                assertEquals("/authorize", uri.path)
                val params = decode(uri.rawQuery)
                val redirect = params.getValue("redirect_uri")
                val nonce = params.getValue("state")
                challenge = params.getValue("code_challenge")
                assertEquals("S256", params.getValue("code_challenge_method"))
                assertContains(params.getValue("scope"), "ShortNotes.ReadWrite")
                assertEquals(400, receive(http, "$redirect?state=wrong&code=wrong"))
                assertEquals(200, receive(http, "$redirect?state=$nonce&code=fixture-code"))
            }, authority = fixture.base.toString())
            assertEquals(MicrosoftAccountStatus.Disconnected, account.status())
            account.connect()
            assertEquals(MicrosoftAccountStatus.Connected, account.status())
            val exchange = decode(fixture.requests.single().body)
            assertEquals("fixture-code", exchange["code"])
            val digest = MessageDigest.getInstance("SHA-256").digest(exchange.getValue("code_verifier").toByteArray(UTF_8))
            assertEquals(challenge, Base64.getUrlEncoder().withoutPadding().encodeToString(digest))
            val cache = Files.list(state).use { it.toList().single() }
            assertFalse(Files.readAllBytes(cache).toString(UTF_8).contains("fixture-refresh"))

            val restarted = MicrosoftAccount(clientId, state, http, browse = {
                error("Refreshing must not open a browser.")
            }, authority = fixture.base.toString())
            val (token, connection) = restarted.accessToken()
            assertEquals("fixture-access", token)
            val refresh = decode(fixture.requests.last().body)
            assertEquals("fixture-refresh", refresh["refresh_token"])
            assertEquals("refresh_token", refresh["grant_type"])
            restarted.disconnect()
            assertEquals(MicrosoftAccountStatus.Disconnected, restarted.status())
            assertFailsWith<BadInputException> { restarted.accessToken(connection) }
            assertFalse(Files.exists(cache))
        }
    }

    private fun receive(http: HttpClient, url: String): Int = http.send(
        HttpRequest.newBuilder(URI.create(url)).GET().build(),
        HttpResponse.BodyHandlers.discarding(),
    ).statusCode()

    private fun decode(fields: String): Map<String, String> = fields.split('&').associate { field ->
        field.substringBefore('=') to URLDecoder.decode(field.substringAfter('='), UTF_8)
    }
}
