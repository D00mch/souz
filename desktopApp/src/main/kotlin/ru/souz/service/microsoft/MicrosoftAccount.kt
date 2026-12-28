package ru.souz.service.microsoft

import com.fasterxml.jackson.databind.JsonNode
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.souz.llms.restJsonMapper
import ru.souz.tool.BadInputException
import ru.souz.ui.host.MicrosoftAccountHost
import ru.souz.ui.host.MicrosoftAccountStatus
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

internal class MicrosoftAccount(
    private val clientId: String,
    stateRoot: Path,
    private val http: HttpClient,
    private val browse: (URI) -> Unit,
    private val authority: String = "https://login.microsoftonline.com/common/oauth2/v2.0",
) : MicrosoftAccountHost {
    // The owner starts and cancels sign-in from Settings. Background tools only refresh an existing session.
    private val lock = Mutex()
    private val authentication = Mutex()
    private val clientUuid = runCatching { UUID.fromString(clientId).toString() }.getOrNull()
    private var session: Session? = null
    private var generation = UUID.randomUUID().toString()
    private val cache = stateRoot.resolve("microsoft-$clientUuid.dpapi")

    private class Session(val access: String, val refresh: String, val expires: Instant)

    override suspend fun status(): MicrosoftAccountStatus = lock.withLock {
        when {
            clientUuid == null -> MicrosoftAccountStatus.Unconfigured
            session != null || Files.exists(cache) -> MicrosoftAccountStatus.Connected
            else -> MicrosoftAccountStatus.Disconnected
        }
    }

    override suspend fun connect() {
        if (!authentication.tryLock()) throw BadInputException("Microsoft sign-in is already in progress.")
        try {
            val app = clientUuid ?: throw BadInputException("Set SOUZ_MICROSOFT_CLIENT_ID to the Souz application ID.")
            val version = lock.withLock { generation }
            val tokens = authorize(app)
            lock.withLock {
                if (version != generation) throw BadInputException("Microsoft sign-in was cancelled.")
                setSession(tokens, UUID.randomUUID().toString())
            }
        } finally {
            authentication.unlock()
        }
    }

    override suspend fun disconnect() {
        lock.withLock {
            Files.deleteIfExists(cache)
            session = null
            generation = UUID.randomUUID().toString()
        }
    }

    suspend fun accessToken(requiredGeneration: String? = null): Pair<String, String> = lock.withLock {
        if (requiredGeneration != null && requiredGeneration != generation)
            throw BadInputException("The Microsoft account connection changed. Request a new approval.")
        val current = session
        val activeGeneration = generation
        if (current != null && current.expires.isAfter(Instant.now().plusSeconds(60))) {
            return@withLock current.access to activeGeneration
        }

        val app = clientUuid ?: throw BadInputException("The Outlook integration needs a Souz Microsoft application ID.")
        val refresh = current?.refresh ?: readRefreshToken()
        val tokens = try {
            exchange(mapOf("client_id" to app, "grant_type" to "refresh_token", "refresh_token" to refresh), refresh)
        } catch (error: MicrosoftTokenException) {
            if (error.needsSignIn) {
                session = null
                Files.deleteIfExists(cache)
                generation = UUID.randomUUID().toString()
            }
            throw error
        }
        setSession(tokens, activeGeneration)
        tokens.access to activeGeneration
    }

    private suspend fun readRefreshToken(): String = withContext(Dispatchers.IO) {
        if (!Files.exists(cache)) throw BadInputException("Connect Outlook in Souz Settings first.")
        try {
            val plain = Crypt32Util.cryptUnprotectData(Files.readAllBytes(cache))
            try {
                String(plain, UTF_8)
            } finally {
                plain.fill(0)
            }
        } catch (error: IOException) {
            throw BadInputException("Cannot read the Microsoft sign-in. Disconnect and reconnect in Settings.")
        } catch (error: com.sun.jna.platform.win32.Win32Exception) {
            throw BadInputException("Cannot unlock the Microsoft sign-in for this Windows user.")
        }
    }

    private suspend fun setSession(tokens: Session, version: String) = withContext(Dispatchers.IO) {
        val plain = tokens.refresh.toByteArray(UTF_8)
        val encrypted = try {
            Crypt32Util.cryptProtectData(plain)
        } finally {
            plain.fill(0)
        }
        Files.createDirectories(cache.parent)
        val temporary = Files.createTempFile(cache.parent, "microsoft-session-", ".tmp")
        try {
            Files.write(temporary, encrypted)
            Files.move(temporary, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        session = tokens
        generation = version
    }

    private suspend fun authorize(app: String): Session {
        val state = randomCode()
        val verifier = randomCode()
        val challenge = base64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(UTF_8)))
        val authCode = CompletableDeferred<String>()
        val callback = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val redirect = "http://localhost:${callback.address.port}$callbackPath"
        try {
            callback.createContext(callbackPath) { exchange ->
                exchange.use {
                    val params = exchange.requestURI.rawQuery.orEmpty().split('&').mapNotNull { pair ->
                        val key = pair.substringBefore('=')
                        if ('=' !in pair) null else runCatching { key to URLDecoder.decode(pair.substringAfter('='), UTF_8) }.getOrNull()
                    }.groupBy({ it.first }, { it.second })
                    val verified = exchange.requestMethod == "GET" && exchange.requestURI.path == callbackPath &&
                        params["state"]?.singleOrNull() == state
                    val code = params["code"]?.singleOrNull()
                    val message = if (verified && !code.isNullOrBlank()) {
                        authCode.complete(code)
                        "Microsoft sign-in completed. Return to Souz."
                    } else {
                        if (verified) authCode.completeExceptionally(BadInputException("Microsoft sign-in was declined or failed."))
                        "Microsoft sign-in could not be completed. Return to Souz."
                    }
                    exchange.responseHeaders.add("Content-Type", "text/plain; charset=UTF-8")
                    exchange.responseHeaders.add("Cache-Control", "no-store")
                    exchange.sendResponseHeaders(if (verified) 200 else 400, message.toByteArray(UTF_8).size.toLong())
                    exchange.responseBody.write(message.toByteArray(UTF_8))
                }
            }
            callback.start()
            val parameters = mapOf(
                "client_id" to app,
                "redirect_uri" to redirect,
                "response_type" to "code",
                "response_mode" to "query",
                "code_challenge_method" to "S256",
                "code_challenge" to challenge,
                "state" to state,
                "scope" to scopes,
                "prompt" to "select_account",
            )
            withContext(Dispatchers.IO) { browse(URI.create("$authority/authorize?${form(parameters)}")) }
            val code = withTimeoutOrNull(180_000) { authCode.await() }
                ?: throw BadInputException("Microsoft sign-in expired. Try connecting again.")
            return exchange(
                mapOf(
                    "client_id" to app,
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "code_verifier" to verifier,
                    "redirect_uri" to redirect,
                ),
            )
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { callback.stop(1) }
        }
    }

    private suspend fun exchange(parameters: Map<String, String>, previousRefresh: String? = null): Session {
        val response = http.sendAsync(
            HttpRequest.newBuilder(URI.create("$authority/token")).timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(parameters))).build(),
            HttpResponse.BodyHandlers.ofString(),
        ).await()
        if (response.statusCode() != 200) {
            val code = runCatching { restJsonMapper.readTree(response.body()).text("error") }.getOrNull()
            throw MicrosoftTokenException(code == "invalid_grant" || code == "interaction_required")
        }
        val json = runCatching { restJsonMapper.readTree(response.body()) }.getOrNull()
            ?: throw BadInputException("Microsoft returned an invalid sign-in response.")
        val access = json.text("access_token")
            ?: throw BadInputException("Microsoft returned no access token.")
        val refresh = json.text("refresh_token") ?: previousRefresh
            ?: throw BadInputException("Microsoft did not grant offline access.")
        return Session(access, refresh, Instant.now().plusSeconds(json.path("expires_in").asLong(0)))
    }

    private companion object {
        const val callbackPath = "/souz-microsoft"
        const val scopes = "offline_access https://graph.microsoft.com/User.Read " +
            "https://graph.microsoft.com/Mail.ReadWrite https://graph.microsoft.com/Mail.Send " +
            "https://graph.microsoft.com/Calendars.ReadWrite https://graph.microsoft.com/ShortNotes.ReadWrite"
        fun form(fields: Map<String, String>) = fields.entries.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, UTF_8)}"
        }
        fun randomCode() = base64(ByteArray(32).also(SecureRandom()::nextBytes))
        fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

private class MicrosoftTokenException(val needsSignIn: Boolean) : Exception(
    if (needsSignIn) "The Microsoft connection expired. Reconnect in Settings."
    else "Microsoft rejected sign-in. Check the app registration and account policy.",
)

internal fun JsonNode.text(key: String): String? = path(key).takeIf { it.isTextual }?.asText()?.takeIf(String::isNotBlank)
