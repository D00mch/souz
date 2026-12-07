package ru.souz.backend.client

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import ru.souz.backend.events.model.AgentLiveEvent
import ru.souz.backend.events.model.AssistantMessagePayload
import ru.souz.backend.storage.postgres.PostgresOrionDelivery
import ru.souz.llms.restJsonMapper

internal class OrionRestTransport(
    config: OrionRestConfig,
    private val delivery: PostgresOrionDelivery,
    private val mcp: OrionMcpProvider,
    private val registry: ClientThreadRuntimeRegistry,
    private val client: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build(),
) : AutoCloseable {
    private val integrations = config.clients
    private val destinations = integrations.filterValues { it.webhookUrl != null || it.deliveryMcpUrl != null || it.mcpUrl != null }
    val enabled: Boolean get() = destinations.isNotEmpty()

    fun integrationId(token: String): String? = integrations.entries.firstOrNull { (_, integration) ->
        integration.proxyToken?.let { MessageDigest.isEqual(it.encodeToByteArray(), token.encodeToByteArray()) } == true
    }?.key

    private val logger = LoggerFactory.getLogger(OrionRestTransport::class.java)
    private val progress = Channel<AgentLiveEvent>(64)

    fun offerProgress(event: AgentLiveEvent) {
        if (enabled && event.payload is AssistantMessagePayload && event.executionId != null) progress.trySend(event)
    }

    fun start(scope: CoroutineScope) {
        if (!enabled) return
        scope.launch {
            for ((_, _, chatId, executionId, type, payload, createdAt) in progress) {
                val threadId = checkNotNull(executionId)
                try {
                    val binding = delivery.binding(threadId, createdAt) ?: continue
                    val integration = destinations[binding.integrationId] ?: continue
                    if (integration.webhookUrl == null) continue
                    val sequence = registry.nextProgressOrder(threadId, binding.requestId) ?: continue
                    sendEvent(integration, OrionDeliveryEvent(
                        eventId = "$threadId:${binding.requestId}:$sequence",
                        type = type.value,
                        chatId = chatId,
                        threadId = threadId,
                        requestId = binding.requestId,
                        deviceId = binding.deviceId,
                        payload = restJsonMapper.valueToTree(mapOf("text" to (payload as AssistantMessagePayload).content)),
                        order = sequence,
                    ), timeout = Duration.ofSeconds(1))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    logger.debug("Orion progress delivery dropped: threadId={}", threadId)
                }
            }
        }
        repeat(2) {
            scope.launch {
                while (isActive) {
                    try {
                        val claim = delivery.claim(destinations.keys)
                        if (claim == null) {
                            delay(100.milliseconds)
                            continue
                        }
                        val retry = try {
                            sendFinal(claim.integrationId, claim.mode, claim.event)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            true
                        }
                        val backoff = (250L shl (claim.attempts - 1).coerceIn(0, 6)).coerceAtMost(10_000)
                        delivery.settle(claim, backoff.takeIf { retry && claim.attempts < 16 })
                        logger.info("Orion final delivery: threadId={} mode={} attempt={} retryable={}",
                            claim.event.threadId, claim.mode, claim.attempts, retry)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        logger.warn("Orion final delivery worker could not access its queue.")
                        delay(500.milliseconds)
                    }
                }
            }
        }
    }

    private suspend fun sendFinal(integrationId: String, mode: String, event: OrionDeliveryEvent): Boolean {
        val status = when (mode) {
            "event" -> {
                val integration = destinations.getValue(integrationId)
                if (integration.webhookUrl == null) return false
                sendEvent(integration, event)
            }
            "tool" -> return !mcp.deliver(integrationId, event)
            else -> error("Unsupported delivery mode")
        }
        return status == 408 || status == 429 || status >= 500
    }

    private suspend fun sendEvent(
        integration: ClientRestIntegration, event: OrionDeliveryEvent, timeout: Duration = Duration.ofSeconds(4),
    ): Int =
        post(checkNotNull(integration.webhookUrl), restJsonMapper.writeValueAsBytes(event), timeout)
            .header("Authorization", "Bearer ${checkNotNull(integration.outboundToken)}")
            .build().let { request -> client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode() }

    suspend fun forward(
        owner: String, path: String, body: ByteArray, userId: String, proxyToken: String,
    ): Pair<Int, String>? {
        val origin = httpAddress(owner.substringBefore('#')) ?: return null
        if (origin.path.orEmpty().trimEnd('/').isNotEmpty()) return null
        val request = post(origin.toString().trimEnd('/') + path, body, Duration.ofSeconds(6))
            .header("X-Souz-Proxy-Auth", proxyToken)
            .header("X-User-Id", userId)
            .header("X-Souz-Forwarded", "1")
            .build()
        return try {
            val response = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).await()
            response.body().use { response.statusCode() to it.readNBytes(65_536).decodeToString() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun post(url: String, body: ByteArray, timeout: Duration): HttpRequest.Builder =
        HttpRequest.newBuilder(URI(url)).timeout(timeout).header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))

    override fun close() {
        progress.close()
        client.close()
    }
}
