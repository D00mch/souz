package ru.souz.backend.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.module.kotlin.readValue
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import ru.souz.backend.common.BackendConfigurationException
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.events.model.AgentLiveEvent
import ru.souz.backend.events.model.AssistantMessagePayload
import ru.souz.backend.http.BackendOpenApiSecurity
import ru.souz.llms.LLMToolSetup
import ru.souz.backend.storage.postgres.PostgresClientDelivery
import ru.souz.llms.restJsonMapper

internal const val REST_FORWARDED = "X-Souz-Forwarded"

data class ClientRestIntegration(
    val proxyToken: String,
    val webhookUrl: String? = null,
    val atlasProject: String? = null,
    val userChannel: String = "B2C",
) {
    override fun toString(): String = "ClientRestIntegration(atlasEnabled=${atlasProject != null})"
}

data class ClientRestTransportConfig(
    val integrations: Map<String, ClientRestIntegration> = emptyMap(),
    val ownerOrigin: String? = null,
    val atlas: AtlasToolCatalogConfig? = null,
) {
    internal fun validate() {
        val proxyTokens = mutableSetOf<String>()
        for ((id, client) in integrations) {
            require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"))) { "Invalid REST client integration ID." }
            require(client.proxyToken.isNotBlank() && client.proxyToken == client.proxyToken.trim() && proxyTokens.add(client.proxyToken)) {
                "Each REST client integration requires a distinct proxy token."
            }
            client.webhookUrl?.let(::validateEndpoint)
            client.atlasProject?.let { project ->
                require(project.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}"))) { "Invalid Atlas project ID." }
                require(atlas != null && client.userChannel.isNotBlank()) { "Atlas project requires a catalogue and user channel." }
            }
        }
        require(ownerOrigin == null || restOrigin(ownerOrigin) != null) {
            "SOUZ_REST_ADVERTISE_URL must be an HTTP(S) origin without a path."
        }
        atlas?.validate()
    }

    private fun validateEndpoint(value: String) {
        require(!httpUri(value)?.path.isNullOrEmpty()) { "Invalid REST client endpoint." }
    }

    companion object {
        internal fun load(
            integrations: String?,
            ownerOrigin: String?,
            atlasUrl: String? = null,
            atlasEnvironment: String? = null,
            atlasToken: String? = null,
        ): ClientRestTransportConfig {
            val clients: Map<String, ClientRestIntegration> = if (integrations == null) emptyMap() else try {
                restJsonMapper.readValue(integrations)
            } catch (_: JsonProcessingException) {
                throw BackendConfigurationException("SOUZ_REST_CLIENTS must be a JSON object keyed by integration ID.")
            }
            val atlas = if (atlasUrl != null || atlasToken != null) {
                AtlasToolCatalogConfig(atlasUrl.orEmpty(), atlasEnvironment ?: "ift", atlasToken.orEmpty())
            } else null
            return ClientRestTransportConfig(clients, ownerOrigin?.trim()?.trimEnd('/')?.takeIf(String::isNotEmpty), atlas)
        }
    }
}

internal fun httpUri(value: String): URI? = runCatching { URI.create(value) }.getOrNull()?.takeIf {
    (it.scheme == "http" || it.scheme == "https") && it.host != null &&
        it.userInfo == null && it.query == null && it.fragment == null
}

private fun restOrigin(value: String): URI? = httpUri(value)?.takeIf { it.path.isEmpty() }

internal class ClientRestTransport(
    private val config: ClientRestTransportConfig,
    private val delivery: PostgresClientDelivery,
    private val registry: ClientThreadRuntimeRegistry,
    clock: Clock,
) : AutoCloseable {
    val enabled: Boolean get() = config.integrations.isNotEmpty()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build()
    private val atlas = config.atlas?.let { AtlasToolCatalog(it, http, clock::instant) }
    private val webhookClients = config.integrations.filterValues { it.webhookUrl != null }
    private val progress = Channel<AgentLiveEvent>(64)
    private val logger = LoggerFactory.getLogger(ClientRestTransport::class.java)

    fun integrationId(proxyToken: String?): String? {
        val credential = proxyToken?.encodeToByteArray() ?: return null
        return config.integrations.entries.firstOrNull {
            MessageDigest.isEqual(credential, it.value.proxyToken.encodeToByteArray())
        }?.key
    }

    val hasAtlas: Boolean get() = atlas != null

    suspend fun skills(chat: Chat): List<LLMToolSetup> {
        val client = config.integrations[chat.clientIntegrationId] ?: return emptyList()
        val project = client.atlasProject ?: return emptyList()
        return checkNotNull(atlas).skills(project, chat, client.userChannel, registry)
    }

    fun hasWebhook(chat: Chat): Boolean = chat.clientIntegrationId in webhookClients

    fun onProgress(event: AgentLiveEvent) {
        if (webhookClients.isNotEmpty() && event.payload is AssistantMessagePayload && event.executionId != null) {
            progress.trySend(event)
        }
    }

    private suspend fun sendProgress(event: AgentLiveEvent) {
        try {
            val threadId = event.executionId ?: return
            val target = delivery.activeTurn(threadId, event.createdAt) ?: return
            val client = webhookClients[target.integrationId] ?: return
            val order = registry.nextProgressOrder(threadId, target.requestKey) ?: return
            val text = (event.payload as AssistantMessagePayload).content
            send(client, ClientRestEvent(target.chatId, false, text, order = order), Duration.ofSeconds(1))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            logger.debug("Client progress could not be sent")
        }
    }

    fun start(scope: CoroutineScope) {
        if (webhookClients.isEmpty()) return
        scope.launch { for (event in progress) sendProgress(event) }
        scope.launch {
            while (isActive) {
                try {
                    val claim = delivery.claim(webhookClients.keys)
                    if (claim == null) {
                        delay(100.milliseconds)
                        continue
                    }
                    val delivered = send(webhookClients.getValue(claim.integrationId), claim.event, Duration.ofSeconds(4), claim.deliveryKey)
                    val retryDelay = if (delivered) null else 500L shl (claim.attempt - 1).coerceIn(0, 7)
                    delivery.settle(claim, retryDelay)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    logger.warn("Could not read the REST client delivery queue")
                    delay(500.milliseconds)
                }
            }
        }
    }

    private suspend fun send(
        client: ClientRestIntegration, event: ClientRestEvent, timeout: Duration, deliveryKey: UUID? = null,
    ): Boolean = try {
        val request = post(checkNotNull(client.webhookUrl), restJsonMapper.writeValueAsBytes(event), timeout)
            .apply { deliveryKey?.let { header("Idempotency-Key", it.toString()) } }.build()
        http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode() in 200..299
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        logger.debug("REST client webhook could not be reached")
        false
    }

    suspend fun forward(
        owner: String, path: String, userId: String, proxyToken: String, body: ByteArray, idempotencyKey: String?,
    ): HttpResponse<ByteArray>? {
        val origin = restOrigin(owner.substringBefore('#', missingDelimiterValue = "")) ?: return null
        if (origin.toString() == config.ownerOrigin) return null
        val request = post("$origin$path", body, Duration.ofSeconds(7))
            .header(BackendOpenApiSecurity.USER_IDENTITY_HEADER, userId)
            .header(BackendOpenApiSecurity.PROXY_AUTH_HEADER, proxyToken)
            .header(REST_FORWARDED, "1")
            .apply { idempotencyKey?.let { header("Idempotency-Key", it) } }
            .build()
        return try {
            http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).await()
        } catch (_: IOException) {
            null
        }
    }

    private fun post(url: String, body: ByteArray, timeout: Duration) = HttpRequest.newBuilder(URI.create(url))
        .timeout(timeout).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body))

    override fun close() {
        progress.close()
        http.close()
    }
}
