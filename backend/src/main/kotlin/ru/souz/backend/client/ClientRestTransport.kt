package ru.souz.backend.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.readValue
import java.io.IOException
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
import ru.souz.backend.http.BackendOpenApiSecurity
import ru.souz.llms.LLMRequest
import ru.souz.backend.storage.postgres.PostgresClientDelivery
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpHttpSession
import ru.souz.mcp.McpNetworkPolicy
import ru.souz.mcp.createMcpHttpClient

internal const val REST_FORWARDED = "X-Souz-Forwarded"

data class ClientRestIntegration(
    val proxyToken: String,
    val webhookUrl: String? = null,
    val outboundToken: String? = null,
    val mcpUrl: String? = null,
    val atlasProject: String? = null,
    val toolCallUrl: String? = null,
    val atlasExcludedTools: Set<String> = emptySet(),
) {
    internal val authorizationHeader: String get() = "Bearer ${checkNotNull(outboundToken)}"

    override fun toString(): String = "ClientRestIntegration(mcpEnabled=${mcpUrl != null}, atlasEnabled=${atlasProject != null})"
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
            val outboundToken = client.outboundToken
            require(
                if (outboundToken == null) client.webhookUrl == null && client.mcpUrl == null && client.toolCallUrl == null
                else outboundToken.isNotBlank() && outboundToken.none(Char::isISOControl),
            ) {
                "A webhook or tool endpoint requires a valid outbound token."
            }
            client.webhookUrl?.let(::validateEndpoint)
            client.mcpUrl?.let(::validateEndpoint)
            client.toolCallUrl?.let(::validateEndpoint)
            val project = client.atlasProject
            if (project != null) {
                require(project.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}"))) { "Invalid Atlas project ID." }
                require(atlas != null && client.toolCallUrl != null && client.mcpUrl == null) {
                    "Atlas-backed clients require Atlas configuration and toolCallUrl."
                }
            } else {
                require(client.toolCallUrl == null && client.atlasExcludedTools.isEmpty()) { "Configure atlasProject for Atlas-backed tools." }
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
) : AutoCloseable {
    val enabled: Boolean get() = config.integrations.isNotEmpty()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build()
    private val atlas = config.atlas?.let { AtlasToolCatalog(it, http) }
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

    fun hasToolEndpoint(chat: Chat): Boolean = config.integrations[chat.clientIntegrationId]?.let {
        it.toolCallUrl != null || it.mcpUrl != null
    } == true

    suspend fun withAtlasTools(channel: ClientToolChannel): ClientToolChannel {
        val client = config.integrations[channel.chat.clientIntegrationId] ?: return channel
        val project = client.atlasProject ?: return channel
        val tools = checkNotNull(atlas).tools(project, client.atlasExcludedTools)
        return channel.copy(
            tools = (tools.orEmpty() + channel.tools).distinctBy { it.name },
            discoveryComplete = tools != null,
            discoverable = false,
        )
    }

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
                    val retry = code !in 200..299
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

    suspend fun forward(
        owner: String, path: String, userId: String, proxyToken: String, body: ByteArray,
    ): HttpResponse<ByteArray>? {
        val origin = restOrigin(owner.substringBefore('#', missingDelimiterValue = "")) ?: return null
        if (origin.toString() == config.ownerOrigin) return null
        val request = post("$origin$path", body, Duration.ofSeconds(7))
            .header(BackendOpenApiSecurity.USER_IDENTITY_HEADER, userId)
            .header(BackendOpenApiSecurity.PROXY_AUTH_HEADER, proxyToken)
            .header(REST_FORWARDED, "1")
            .build()
        return try {
            http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).await()
        } catch (_: IOException) {
            null
        }
    }

    suspend fun callTool(
        chat: Chat, threadId: UUID, callId: String, deadline: Instant, name: String, arguments: Map<String, Any?>,
    ): ClientToolOutcome {
        val client = config.integrations[chat.clientIntegrationId] ?: return failure("failed", "tool_unavailable")
        val turn = delivery.activeTurn(threadId, Instant.now())?.takeIf { it.chatId == chat.id }
        val routing = if (turn == null) "X-Chat-Id" to chat.id.toString() else "X-Turn-Id" to turn.turnId.toString()
        val headers = mapOf(routing, "Authorization" to client.authorizationHeader,
            "X-Tool-Call-Id" to callId, "X-Tool-Deadline-At" to deadline.toString())
        val timeLeft = Duration.between(Instant.now(), deadline).toMillis()
        return try {
            withTimeoutOrNull(timeLeft.milliseconds) {
                val endpoint = client.toolCallUrl
                if (endpoint != null) {
                    callRestTool(endpoint, headers, Duration.ofMillis(timeLeft), name, arguments)
                } else {
                    val mcpUrl = client.mcpUrl ?: return@withTimeoutOrNull failure("failed", "tool_unavailable")
                    val session = McpHttpSession.connect(checkNotNull(mcp), mcpUrl, timeLeft, requestHeaders = headers)
                    try {
                        parseClientRestToolOutcome(restJsonMapper.readTree(session.callTool(name, arguments)))
                            ?: failure("failed", "invalid_tool_result")
                    } finally {
                        session.close()
                    }
                }
            } ?: failure("timed_out", "client_tool_timed_out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure("failed", "client_tool_outcome_unknown")
        }
    }

    private suspend fun callRestTool(
        endpoint: String, headers: Map<String, String>, timeout: Duration, name: String, arguments: Map<String, Any?>,
    ): ClientToolOutcome {
        val body = restJsonMapper.writeValueAsBytes(mapOf("name" to name, "arguments" to arguments))
        val request = post(endpoint, body, timeout)
        headers.forEach { (key, value) -> request.header(key, value) }
        val reply = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray()).await()
        return when (reply.statusCode()) {
            200 -> parseToolOutcome(restJsonMapper.readTree(reply.body())) ?: failure("failed", "invalid_tool_result")
            400 -> failure("failed", "invalid_client_tool_request")
            404 -> failure("failed", "tool_unavailable")
            else -> failure("failed", "client_tool_outcome_unknown")
        }
    }

    suspend fun hasTool(channel: ClientToolChannel, name: String): Boolean {
        val chat = channel.chat
        val client = config.integrations[chat.clientIntegrationId]
        if (client?.atlasProject != null) return channel.tools.any { it.name == name }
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
    if (outcome.path("status").asText() == "succeeded" && response.path("isError").asBoolean()) return null
    return parseToolOutcome(outcome)
}

private fun parseToolOutcome(outcome: JsonNode): ClientToolOutcome? {
    val status = outcome.path("status").asText()
    val result = outcome["result"]?.takeUnless(JsonNode::isNull)
    val error = outcome["error"]?.takeUnless(JsonNode::isNull)
    if (status == "succeeded") {
        return if (result?.isObject == true && error == null) {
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
