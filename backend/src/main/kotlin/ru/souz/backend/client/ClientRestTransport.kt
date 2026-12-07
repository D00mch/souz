package ru.souz.backend.client

import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.events.model.AgentLiveEvent
import ru.souz.backend.events.model.AssistantMessagePayload
import ru.souz.backend.storage.postgres.PostgresClientDelivery
import ru.souz.llms.LLMRequest
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpHttpSession
import ru.souz.mcp.McpNetworkPolicy
import ru.souz.mcp.McpTimeoutException
import ru.souz.mcp.createMcpHttpClient

internal class ClientRestTransport(
    private val clients: Map<String, ClientRestIntegration>,
    private val delivery: PostgresClientDelivery,
    private val registry: ClientThreadRuntimeRegistry,
) : AutoCloseable {
    val enabled: Boolean get() = clients.isNotEmpty()
    private val webhookClients = clients.filterValues { it.webhookUrl != null }
    private val http = clients.values.flatMap { listOfNotNull(it.webhookUrl, it.mcpUrl) }.toSet()
        .takeIf { it.isNotEmpty() }?.let { createMcpHttpClient(McpNetworkPolicy(it)) }
    private val progress = Channel<AgentLiveEvent>(64)
    private val logger = LoggerFactory.getLogger(ClientRestTransport::class.java)

    fun integrationId(proxyToken: String?): String? {
        val credential = proxyToken?.encodeToByteArray() ?: return null
        return clients.entries.firstOrNull {
            MessageDigest.isEqual(credential, it.value.proxyToken.encodeToByteArray())
        }?.key
    }

    fun hasToolEndpoint(chat: Chat): Boolean = clients[chat.clientIntegrationId]?.mcpUrl != null

    fun hasWebhook(chat: Chat): Boolean = chat.clientIntegrationId in webhookClients

    fun onProgress(event: AgentLiveEvent) {
        if (webhookClients.isNotEmpty() && event.payload is AssistantMessagePayload && event.executionId != null) {
            progress.trySend(event)
        }
    }

    fun start(scope: CoroutineScope) {
        if (webhookClients.isEmpty()) return
        scope.launch {
            for ((_, _, _, executionId, _, payload, createdAt) in progress) {
                try {
                    val threadId = checkNotNull(executionId)
                    val target = delivery.activeTurn(threadId, createdAt) ?: continue
                    val client = webhookClients[target.integrationId] ?: continue
                    val order = registry.nextProgressOrder(threadId, target.turnId) ?: continue
                    val progressText = (payload as AssistantMessagePayload).content
                    send(client, ClientRestEvent(target.turnId, ClientRestResult(text = progressText), order), Duration.ofSeconds(1))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    logger.debug("Client progress could not be sent")
                }
            }
        }
        scope.launch {
            while (isActive) {
                try {
                    val claim = delivery.claim(webhookClients.keys)
                    if (claim == null) {
                        delay(100.milliseconds)
                        continue
                    }
                    val status = send(webhookClients.getValue(claim.integrationId), claim.event, Duration.ofSeconds(4))
                    if (status != 408 && status != 429 && status < 500) delivery.finishAttempt(claim)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    logger.warn("REST final delivery will be retried")
                    delay(500.milliseconds)
                }
            }
        }
    }

    private suspend fun send(client: ClientRestIntegration, event: ClientRestEvent, timeout: Duration): Int {
        return checkNotNull(http).post(checkNotNull(client.webhookUrl)) {
            bearerAuth(checkNotNull(client.outboundToken))
            contentType(ContentType.Application.Json)
            timeout { requestTimeoutMillis = timeout.toMillis() }
            setBody(restJsonMapper.writeValueAsBytes(event))
        }.status.value
    }

    suspend fun callTool(
        chat: Chat, threadId: UUID, callId: String, deadline: Instant, name: String, arguments: Map<String, Any?>,
    ): ClientToolOutcome {
        val client = clients[chat.clientIntegrationId]
        val endpoint = client?.mcpUrl ?: return failure("failed", "tool_unavailable")
        val discovering = name == REST_TOOL_DISCOVERY_NAME
        val turn = if (discovering) null else delivery.activeTurn(threadId, Instant.now())?.takeIf { it.chatId == chat.id }
        val headers = buildMap {
            put("Authorization", "Bearer ${client.outboundToken}")
            if (turn == null) put("X-Chat-Id", chat.id.toString()) else put("X-Turn-Id", turn.turnId.toString())
            if (!discovering) {
                put("X-Tool-Call-Id", callId)
                put("X-Tool-Deadline-At", deadline.toString())
            }
        }
        val timeLeft = Duration.between(Instant.now(), deadline).toMillis()
        return try {
            withTimeoutOrNull(timeLeft.milliseconds) {
                val session = McpHttpSession.connect(checkNotNull(http), endpoint, timeLeft, headers)
                try {
                    if (discovering) session.discoverTools() else toolOutcome(session.callTool(name, arguments))
                } finally {
                    session.close()
                }
            } ?: failure("timed_out", "client_tool_timed_out")
        } catch (_: McpTimeoutException) {
            failure("timed_out", "client_tool_timed_out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure("failed", if (discovering) "invalid_client_tool_catalogue" else "client_tool_outcome_unknown")
        }
    }

    private suspend fun McpHttpSession.discoverTools(): ClientToolOutcome {
        val definitions = listTools().map { tool ->
            ClientToolDefinition(tool.name, tool.description.ifBlank { tool.name },
                restJsonMapper.treeToValue(tool.inputSchema, LLMRequest.Parameters::class.java))
        }
        return ClientToolOutcome("succeeded", restJsonMapper.valueToTree(ClientToolDiscoveryResult(definitions)), null)
    }

    private fun toolOutcome(response: String): ClientToolOutcome {
        val envelope = restJsonMapper.readTree(response)
        val outcome = envelope.path("structuredContent")
        val status = outcome.path("status").asText()
        if (status == "succeeded" && !envelope.path("isError").asBoolean() && outcome.path("result").isObject) {
            return ClientToolOutcome(status, outcome["result"], null)
        }
        if (status != "succeeded" && status in supportedToolResultStatuses) {
            val error = outcome["error"]?.let { ClientError(it.path("code").asText(), it.path("message").asText()) }
            return ClientToolOutcome(status, null, error)
        }
        return failure("failed", "invalid_tool_result")
    }

    private fun failure(status: String, code: String) = ClientToolOutcome(status, null, ClientError(code, "REST client tool call failed."))

    override fun close() {
        progress.close()
        http?.close()
    }
}
