package ru.souz.backend.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.readValue
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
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
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import ru.souz.backend.common.BackendConfigurationException
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.events.model.AgentLiveEvent
import ru.souz.backend.events.model.AssistantMessagePayload
import ru.souz.llms.LLMRequest
import ru.souz.backend.storage.postgres.PostgresClientDelivery
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpHttpSession
import ru.souz.mcp.McpNetworkPolicy
import ru.souz.mcp.createMcpHttpClient

data class ClientRestIntegration(
    val proxyToken: String,
    val webhookUrl: String? = null,
    val outboundToken: String? = null,
    val mcpUrl: String? = null,
) {
    internal val authorizationHeader: String get() = "Bearer ${checkNotNull(outboundToken)}"

    override fun toString(): String = "ClientRestIntegration(mcpEnabled=${mcpUrl != null})"
}

data class ClientRestTransportConfig(
    val integrations: Map<String, ClientRestIntegration> = emptyMap(),
) {
    internal fun validate() {
        val proxyTokens = mutableSetOf<String>()
        for ((id, client) in integrations) {
            require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"))) { "Invalid REST client integration ID." }
            require(client.proxyToken.isNotBlank() && client.proxyToken == client.proxyToken.trim() && proxyTokens.add(client.proxyToken)) {
                "Each REST client integration requires a distinct proxy token."
            }
            val outboundToken = client.outboundToken
            require(
                if (outboundToken == null) client.webhookUrl == null && client.mcpUrl == null
                else outboundToken.isNotBlank() && outboundToken.none(Char::isISOControl),
            ) {
                "A webhook or MCP endpoint requires a valid outbound token."
            }
            client.webhookUrl?.let(::validateEndpoint)
            client.mcpUrl?.let(::validateEndpoint)
        }
    }

    private fun validateEndpoint(value: String) {
        val uri = runCatching { URI.create(value) }.getOrNull()
        require(uri != null && (uri.scheme == "http" || uri.scheme == "https") && uri.host != null &&
            uri.userInfo == null && uri.query == null && uri.fragment == null && !uri.path.isNullOrEmpty()
        ) { "Invalid REST client endpoint." }
    }

    companion object {
        internal fun load(integrations: String?): ClientRestTransportConfig {
            val clients: Map<String, ClientRestIntegration> = if (integrations == null) emptyMap() else try {
                restJsonMapper.readValue(integrations)
            } catch (_: JsonProcessingException) {
                throw BackendConfigurationException("SOUZ_REST_CLIENTS must be a JSON object keyed by integration ID.")
            }
            return ClientRestTransportConfig(clients)
        }
    }
}

internal class ClientRestTransport(
    private val config: ClientRestTransportConfig,
    private val delivery: PostgresClientDelivery,
    private val registry: ClientThreadRuntimeRegistry,
) : AutoCloseable {
    val enabled: Boolean get() = config.integrations.isNotEmpty()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build()
    private val webhookClients = config.integrations.filterValues { it.webhookUrl != null }
    private val mcp = config.integrations.values.mapNotNull { it.mcpUrl }.toSet()
        .takeIf { it.isNotEmpty() }?.let { createMcpHttpClient(McpNetworkPolicy(it)) }
    private val progress = Channel<AgentLiveEvent>(64)
    private val logger = LoggerFactory.getLogger(ClientRestTransport::class.java)

    fun integrationId(proxyToken: String?): String? {
        val credential = proxyToken?.encodeToByteArray() ?: return null
        return config.integrations.entries.firstOrNull {
            MessageDigest.isEqual(credential, it.value.proxyToken.encodeToByteArray())
        }?.key
    }

    fun hasToolEndpoint(chat: Chat): Boolean = config.integrations[chat.clientIntegrationId]?.mcpUrl != null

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
                    send(client, ClientRestEvent(target.turnId, false, (payload as AssistantMessagePayload).content,
                        order = order), Duration.ofSeconds(1))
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
                    val code = try {
                        send(webhookClients.getValue(claim.integrationId), claim.event, Duration.ofSeconds(4))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        503
                    }
                    val retry = code == 408 || code == 429 || code >= 500
                    val wait = 500L shl (claim.attempt - 1).coerceIn(0, 7)
                    delivery.settle(claim, wait.takeIf { retry })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    logger.warn("Could not read the REST client delivery queue")
                    delay(500.milliseconds)
                }
            }
        }
    }

    private suspend fun send(client: ClientRestIntegration, event: ClientRestEvent, timeout: Duration): Int {
        val request = post(checkNotNull(client.webhookUrl), restJsonMapper.writeValueAsBytes(event), timeout)
            .header("Authorization", client.authorizationHeader).build()
        return http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode()
    }

    suspend fun callTool(
        chat: Chat, threadId: UUID, callId: String, deadline: Instant, name: String, arguments: Map<String, Any?>,
    ): ClientToolOutcome {
        val client = config.integrations[chat.clientIntegrationId]
        val endpoint = client?.mcpUrl ?: return failure("failed", "tool_unavailable")
        val turn = delivery.activeTurn(threadId, Instant.now())?.takeIf { it.chatId == chat.id }
        val routing = if (turn == null) "X-Chat-Id" to chat.id.toString() else "X-Turn-Id" to turn.turnId.toString()
        val headers = mapOf(routing, "Authorization" to client.authorizationHeader,
            "X-Tool-Call-Id" to callId, "X-Tool-Deadline-At" to deadline.toString())
        val timeLeft = Duration.between(Instant.now(), deadline).toMillis()
        return try {
            withTimeoutOrNull(timeLeft.milliseconds) {
                val session = McpHttpSession.connect(checkNotNull(mcp), endpoint, timeLeft, requestHeaders = headers)
                try {
                    parseClientRestToolOutcome(restJsonMapper.readTree(session.callTool(name, arguments)))
                        ?: failure("failed", "invalid_tool_result")
                } finally {
                    session.close()
                }
            } ?: failure("timed_out", "client_tool_timed_out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure("failed", "client_tool_outcome_unknown")
        }
    }

    suspend fun hasTool(chat: Chat, name: String): Boolean {
        val client = config.integrations[chat.clientIntegrationId]
        val endpoint = client?.mcpUrl ?: return false
        val headers = mapOf("Authorization" to client.authorizationHeader, "X-Chat-Id" to chat.id.toString())
        return try {
            withTimeoutOrNull(1_000.milliseconds) {
                val session = McpHttpSession.connect(checkNotNull(mcp), endpoint, 1_000, requestHeaders = headers)
                try {
                    session.listTools().any { it.name == name }
                } finally {
                    session.close()
                }
            } ?: false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    suspend fun discoverTools(chat: Chat, timeout: Duration): ClientToolOutcome {
        val client = config.integrations[chat.clientIntegrationId]
        val endpoint = client?.mcpUrl ?: return failure("failed", "tool_unavailable")
        val headers = mapOf("Authorization" to client.authorizationHeader, "X-Chat-Id" to chat.id.toString())
        val millis = timeout.toMillis()
        return try {
            withTimeoutOrNull(millis.milliseconds) {
                val session = McpHttpSession.connect(checkNotNull(mcp), endpoint, millis, requestHeaders = headers)
                try {
                    val definitions = session.listTools().map { tool ->
                        ClientToolDefinition(tool.name, tool.description.ifBlank { tool.name },
                            restJsonMapper.treeToValue(tool.inputSchema, LLMRequest.Parameters::class.java))
                    }
                    ClientToolOutcome("succeeded", restJsonMapper.valueToTree(ClientToolDiscoveryResult(definitions)), null)
                } finally {
                    session.close()
                }
            } ?: failure("timed_out", "client_tool_timed_out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure("failed", "invalid_client_tool_catalogue")
        }
    }

    private fun post(url: String, body: ByteArray, timeout: Duration) = HttpRequest.newBuilder(URI.create(url))
        .timeout(timeout).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body))

    private fun failure(status: String, code: String) = ClientToolOutcome(status, null, ClientError(code, "REST client tool call failed."))

    override fun close() {
        progress.close()
        mcp?.close()
        http.close()
    }
}

internal fun parseClientRestToolOutcome(response: JsonNode): ClientToolOutcome? {
    val outcome = response.path("structuredContent")
    val status = outcome.path("status").asText()
    val result = outcome["result"]?.takeUnless(JsonNode::isNull)
    val error = outcome["error"]?.takeUnless(JsonNode::isNull)
    if (status == "succeeded") {
        return if (!response.path("isError").asBoolean() && result?.isObject == true && error == null) {
            ClientToolOutcome(status, result, null)
        } else {
            null
        }
    }
    if (status !in supportedToolResultStatuses || result != null) return null
    val clientError = error?.let {
        val code = it.path("code").textValue() ?: return null
        val message = it.path("message").textValue() ?: return null
        ClientError(code, message)
    }
    return ClientToolOutcome(status, null, clientError)
}
