package ru.souz.backend.client

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.storage.postgres.PostgresOrionDelivery
import ru.souz.backend.toolcall.repository.ToolCallContext
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpHttpSession
import ru.souz.mcp.McpNetworkPolicy
import ru.souz.mcp.McpTimeoutException
import ru.souz.mcp.createMcpHttpClient

internal class OrionMcpProvider(
    config: OrionRestConfig,
    private val delivery: PostgresOrionDelivery,
) : AutoCloseable {
    private val integrations = config.clients
    private val endpoints = integrations.values.flatMap { listOfNotNull(it.mcpUrl, it.deliveryMcpUrl) }.toSet()
    private val httpClient = if (endpoints.isEmpty()) null else createMcpHttpClient(McpNetworkPolicy(endpoints))

    suspend fun hasDevice(chat: Chat): Boolean {
        val integration = integrations[chat.clientIntegrationId] ?: return false
        val url = integration.mcpUrl ?: return false
        val deviceId = chat.lastClientDeviceId ?: return false
        return try {
            withSession(url, integration, 1_000, bindingHeaders(chat, deviceId)) {
                checkToolAvailability()
                true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    suspend fun call(
        chat: Chat,
        context: ToolCallContext,
        name: String,
        arguments: Map<String, Any?>,
        deadline: Instant,
        bindToTurn: Boolean,
    ): ClientToolOutcome {
        val integration = integrations[chat.clientIntegrationId]
        val url = integration?.mcpUrl ?: return failure("failed", "tool_unavailable", "Client MCP is not configured.")
        val threadId = UUID.fromString(context.executionId)
        val binding = if (bindToTurn) delivery.toolBinding(chat.id, threadId) else null
        if (binding?.active == false) return failure("failed", "tool_unavailable", "The client turn is no longer active.")
        val deviceId = binding?.deviceId ?: chat.lastClientDeviceId
            ?: return failure("failed", "tool_unavailable", "No target device is known for this chat.")
        val headers = buildMap {
            putAll(bindingHeaders(chat, deviceId))
            put("X-Orion-Thread-Id", context.executionId)
            put("X-Orion-Call-Id", context.toolCallId)
            put("X-Orion-Deadline-At", deadline.toString())
            binding?.let { put("X-Orion-Request-Id", it.requestId) }
        }
        try {
            val result = invoke(url, integration, name, arguments, Duration.between(Instant.now(), deadline).toMillis(), headers)
            return toolOutcome(result, context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: McpTimeoutException) {
            return failure("timed_out", "client_tool_timed_out", "Orion tool deadline expired.")
        } catch (_: Exception) {
            return failure("failed", "client_tool_outcome_unknown", "Orion tool transport failed.")
        }
    }

    private fun toolOutcome(reply: JsonNode, context: ToolCallContext): ClientToolOutcome {
        val structured = reply.path("structuredContent")
        val isError = reply.path("isError").asBoolean()
        val status = structured.path("status").asText()
        if (structured.path("kind").asText() == "tool.result") {
            if (structured.path("chatId").asText() != context.chatId || structured.path("threadId").asText() != context.executionId ||
                structured.path("toolCallId").asText() != context.toolCallId || status !in supportedToolResultStatuses ||
                (status == "succeeded" && isError)
            ) {
                return failure("failed", "client_tool_failed", "Invalid Orion tool result.")
            }
            val error = structured["error"]?.takeIf(JsonNode::isObject)?.let {
                ClientError(it.path("code").asText("client_tool_failed"), it.path("message").asText("Client tool failed."))
            }
            return ClientToolOutcome(status, structured["result"]?.takeUnless(JsonNode::isNull), error)
        }
        if (isError || !reply.path("content").isArray) {
            // Older Orion replicas omit correlation fields on errors raised before tool execution.
            if (isError && status != "succeeded" && status in supportedToolResultStatuses && structured.path("error").hasNonNull("code")) {
                val error = structured.path("error")
                return failure(status, error.path("code").asText(), error.path("message").asText("Client tool failed."))
            }
            return failure("failed", "client_tool_failed", "The MCP provider could not complete the tool call.")
        }
        return ClientToolOutcome("succeeded", reply, null)
    }

    suspend fun deliver(integrationId: String, event: OrionDeliveryEvent): Boolean {
        val integration = integrations.getValue(integrationId)
        val url = integration.deliveryMcpUrl ?: return false
        val args = restJsonMapper.convertValue(event, object : TypeReference<Map<String, Any?>>() {})
        val result = invoke(url, integration, "deliver_answer", args, 4_000)
        val accepted = result.path("structuredContent").get("accepted")
        return !result.path("isError").asBoolean() && (accepted == null || accepted.isBoolean && accepted.booleanValue())
    }

    private suspend fun invoke(
        url: String,
        integration: ClientRestIntegration,
        name: String,
        arguments: Map<String, Any?>,
        timeoutMillis: Long,
        headers: Map<String, String> = emptyMap(),
    ): JsonNode = withSession(url, integration, timeoutMillis, headers) { restJsonMapper.readTree(callTool(name, arguments)) }

    private suspend fun <T : Any> withSession(
        url: String,
        integration: ClientRestIntegration,
        timeoutMillis: Long,
        headers: Map<String, String>,
        action: suspend McpHttpSession.() -> T,
    ): T {
        return withTimeoutOrNull(timeoutMillis.coerceAtLeast(0).milliseconds) {
            val session = McpHttpSession.connect(
                checkNotNull(httpClient), url, timeoutMillis,
                requestHeaders = headers + ("Authorization" to "Bearer ${checkNotNull(integration.outboundToken)}"),
            )
            try {
                session.action()
            } finally {
                session.close()
            }
        } ?: throw McpTimeoutException()
    }

    private fun bindingHeaders(chat: Chat, deviceId: String): Map<String, String> = mapOf(
        "X-Orion-User-Id" to chat.userId,
        "X-Orion-Chat-Id" to chat.id.toString(),
        "X-Orion-Device-Id" to deviceId,
    )

    private fun failure(status: String, code: String, message: String) =
        ClientToolOutcome(status, null, ClientError(code, message))

    override fun close() { httpClient?.close() }
}
