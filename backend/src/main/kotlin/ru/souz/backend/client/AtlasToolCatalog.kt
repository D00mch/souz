package ru.souz.backend.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.toKotlinDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import ru.souz.backend.chat.model.Chat
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMResponse
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.restJsonMapper

private val atlasEnvironments = setOf("ift", "mvp", "preprod", "prod")
private val atlasLoopbackHosts = setOf("localhost", "127.0.0.1", "[::1]")
private const val RESPONSE_LIMIT_BYTES = 4 * 1024 * 1024
private const val ACCESS_LIMIT_BYTES = 64 * 1024

class AtlasToolCatalogConfig(val url: String, val environment: String, internal val token: String) {
    internal fun validate() {
        val uri = httpUri(url)
        require(uri != null && (uri.scheme == "https" || uri.host in atlasLoopbackHosts)) {
            "The Atlas Hub URL must use HTTPS outside loopback."
        }
        require(environment in atlasEnvironments) { "Invalid Atlas Hub environment." }
        require(token.isNotBlank() && token == token.trim() && token.none(Char::isISOControl)) {
            "Atlas Hub requires a valid service token."
        }
    }
}

internal class AtlasToolCatalog(
    private val config: AtlasToolCatalogConfig,
    private val http: HttpClient,
    private val now: () -> Instant = Instant::now,
) {
    private class Entry {
        val lock = Mutex()
        var refreshAt: Instant = Instant.EPOCH
        var routes: List<Route> = emptyList()
    }

    private data class Route(
        val fn: LLMRequest.Function,
        val endpoint: URI,
        val floor: Long,
        val appInfo: JsonNode,
        val options: JsonNode,
        val timeout: Duration,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val logger = LoggerFactory.getLogger(AtlasToolCatalog::class.java)
    private val schemaReader = restJsonMapper.readerFor(LLMRequest.Parameters::class.java)
        .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    suspend fun skills(
        project: String, chat: Chat, channel: String, registry: ClientThreadRuntimeRegistry,
    ): List<LLMToolSetup> {
        val entry = entries.computeIfAbsent(project) { Entry() }
        val routes = entry.lock.withLock {
            if (now().isBefore(entry.refreshAt)) return@withLock entry.routes
            val snapshot = try {
                load(project)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn("Atlas catalog is unavailable for project {} ({})", project, error.javaClass.simpleName)
                null
            }
            // Transient refresh failures keep the last snapshot. Every invocation checks its grant.
            if (snapshot != null) entry.routes = snapshot
            entry.refreshAt = now().plusSeconds(if (snapshot == null) 2 else 30)
            entry.routes
        }
        return routes.map { Skill(it, project, chat, channel, registry) }
    }

    private suspend fun requestJson(request: HttpRequest, limit: Int): JsonNode? {
        // The JDK request timeout ends at the headers when streaming a response.
        val (status, bytes) = withTimeoutOrNull(request.timeout().orElseThrow().toKotlinDuration()) {
            try {
                runInterruptible(Dispatchers.IO) {
                    val reply = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                    val code = reply.statusCode()
                    code to reply.body().use { input ->
                        if (code != 200) return@use byteArrayOf()
                        check(reply.headers().firstValueAsLong("Content-Length").orElse(-1) <= limit)
                        input.readNBytes(limit + 1).also { check(it.size <= limit) }
                    }
                }
            } finally {
                // An interrupted body read can surface as an IOException.
                ensureActive()
            }
        } ?: error("Atlas request timed out")
        return when (status) {
            200 -> restJsonMapper.readTree(bytes)
            401, 403, 404 -> null
            else -> error("Atlas returned HTTP $status")
        }
    }

    private suspend fun read(project: String, accessOnly: Boolean): JsonNode? {
        val suffix = if (accessOnly) "?access_only=true" else ""
        val endpoint = "${config.url.trimEnd('/')}/v1/environments/${config.environment}/apps/$project$suffix"
        val request = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofSeconds(2))
            .header("Authorization", "Bearer ${config.token}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .GET().build()
        val app = requestJson(request, if (accessOnly) ACCESS_LIMIT_BYTES else RESPONSE_LIMIT_BYTES) ?: return null
        if (app.path("archived").asBoolean() || app.path("stopped").asBoolean()) return null
        val registry = app.at("/record/registry")
        check(app.path("generation").asLong() >= 1 && registry.path("id").asText() == project &&
            registry.path("revision").asText().isNotBlank() && app.path("revocation_floor").asLong() >= 0)
        return app
    }

    private suspend fun load(project: String): List<Route> {
        val app = read(project, false) ?: return emptyList()
        check(app.at("/record/registry/format").asText() == "app-catalog.project")
        val content = app.at("/record/content")
        val functions = content.path(project).path("functions")
        check(functions.isArray)
        val versions = buildMap {
            for (application in content.path("applications")) for (version in application.path("appVersions")) {
                val id = UUID.fromString(version.path("app_version_id").asText())
                check(put(id, version.path("backend")) == null)
            }
        }
        val floor = app.path("revocation_floor").asLong()
        val routes = functions.mapNotNull { function ->
            val route = function.path("registry").path(project).at("/route/skill").textValue() ?: return@mapNotNull null
            val version = versions.getValue(UUID.fromString(function.path("app_version_id").asText()))
            // Local handlers and gateway-specific executors have no direct HTTP binding.
            if (version.path("executor_type").asText() != "orion_http") return@mapNotNull null
            check(function.at("/registry/format").asText() == "gigachat.signature")
            val adapter = version.at("/config/adapters").path(route).path("http")
            val uri = checkNotNull(httpUri(adapter.path("endpoint").asText()))
            check(uri.scheme == "https" || uri.host in atlasLoopbackHosts && URI(config.url).host in atlasLoopbackHosts)
            check(adapter.path("authorization").asText().isBlank())
            val signature = function.path("content")
            val name = signature.path("name").asText()
            val options = adapter.path("functions").path(name)
            if (adapter.path("functions").size() > 0) check(options.isObject)
            val definition = ClientToolDefinition(name, signature.path("description").asText(),
                schemaReader.readValue(signature.path("parameters").traverse()))
            val timeout = kotlin.time.Duration.parse(adapter.path("timeout").asText("10s")).inWholeMilliseconds
            check(timeout in 1..60_000)
            val normalized = listOf(definition).normalizeClientTools(setOf(CLIENT_TOOL_DISCOVERY_NAME)).single()
            Route(LLMRequest.Function(name, normalized.description, normalized.parameters), uri, floor,
                version.at("/config/app_info"), options, Duration.ofMillis(timeout))
        }
        check(routes.distinctBy { it.fn.name }.size == routes.size)
        return routes
    }

    private inner class Skill(
        val route: Route,
        val project: String,
        val chat: Chat,
        val channel: String,
        val registry: ClientThreadRuntimeRegistry,
    ) : LLMToolSetup {
        override val fn = route.fn

        override suspend fun invoke(functionCall: LLMResponse.FunctionCall) = errorReply("client_context_missing")

        override suspend fun invoke(functionCall: LLMResponse.FunctionCall, meta: ToolInvocationMeta): LLMRequest.Message {
            if (meta.userId != chat.userId || meta.conversationId != chat.id.toString() || meta.requestId == null) {
                return errorReply("client_context_missing")
            }
            val arguments = restJsonMapper.valueToTree<JsonNode>(functionCall.arguments)
            if (functionCall.name != fn.name || clientArgumentsError(fn.parameters, arguments) != null ||
                route.options.path("required_nonblank_strings").any { arguments.path(it.asText()).asText().isBlank() }
            ) return errorReply("invalid_arguments")
            return try {
                val access = read(project, true)
                if (access == null || access.path("revocation_floor").asLong() != route.floor) return errorReply("tool_unavailable")
                val device = registry.currentDevice(UUID.fromString(meta.requestId)) ?: return errorReply("client_context_missing")
                val result = callSkill(functionCall.arguments, device)
                LLMRequest.Message(role = LLMMessageRole.function, name = fn.name, content = result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                logger.warn("Atlas skill {} failed ({})", fn.name, e.javaClass.simpleName)
                errorReply("client_tool_failed")
            }
        }

        private fun errorReply(code: String) = LLMRequest.Message(
            role = LLMMessageRole.function, name = fn.name, content = """{"error":"$code"}""",
        )

        private suspend fun callSkill(arguments: Map<String, Any?>, device: ClientDevice): String {
            val messageId = UUID.randomUUID().leastSignificantBits and Long.MAX_VALUE
            val mapping = route.options.path("argument_mapping")
            val call = mutableMapOf("name" to fn.name, "arguments" to arguments)
            if (mapping.isObject) {
                call["arguments"] = mapping.path("arguments").associate { it.asText() to arguments.getValue(it.asText()) }
                call["processed_arguments"] = checkNotNull(arguments[mapping.path("processed_arguments_field").asText()])
            }
            val payload = mutableMapOf(
                "function_call" to call, "app_info" to route.appInfo,
                "device" to mapOf("deviceId" to device.deviceId, "deviceModel" to device.deviceType),
            )
            for (field in listOf("character", "assistant_settings", "feature_launcher", "meta")) {
                payload[field] = emptyMap<String, String>()
            }
            if (route.options.path("include_empty_message").asBoolean()) payload["message"] = emptyMap<String, String>()
            val body = mapOf(
                "messageName" to "MESSAGE_TO_SKILL", "messageId" to messageId, "sessionId" to chat.id.toString(),
                "uuid" to mapOf("userId" to chat.userId, "userChannel" to channel), "payload" to payload,
            )
            val request = HttpRequest.newBuilder(route.endpoint).timeout(route.timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(restJsonMapper.writeValueAsBytes(body))).build()
            val response = checkNotNull(requestJson(request, RESPONSE_LIMIT_BYTES))
            check(response.path("messageName").asText() == "DATA_FOR_GIGACHAT" &&
                response.path("messageId").longValue() == messageId && response.path("sessionId").asText() == chat.id.toString() &&
                response.at("/uuid/userId").asText() == chat.userId && response.at("/uuid/userChannel").asText() == channel)
            val result = response.at("/payload/function_result")
            check(result.path("name").asText() == fn.name)
            return checkNotNull(result.path("content").textValue())
        }
    }
}
