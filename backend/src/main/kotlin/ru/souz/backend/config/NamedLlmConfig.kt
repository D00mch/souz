package ru.souz.backend.config

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import ru.souz.agent.spi.ModelRouting
import ru.souz.agent.spi.RoutedModel
import ru.souz.llms.codex.CodexEndpoints
import ru.souz.llms.LLMModel
import ru.souz.llms.LlmProvider
import ru.souz.llms.ModelResolution
import ru.souz.llms.findLLMModel
import ru.souz.llms.resolveChatModel
import ru.souz.llms.restJsonMapper

private val externalAlias = Regex("external-[a-z0-9.-]{1,65}-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
internal fun isExternalModel(alias: String) = externalAlias.matches(alias)

/** Backend deployment selections; credentials are deliberately excluded from generated toString methods. */
sealed class NamedLlmModel(val modelId: String, val provider: LlmProvider, val timeoutMillis: Long?) {
    class OpenAI(
        modelId: String, val baseUrl: String, val apiKey: String, val parameters: String? = null, timeoutMillis: Long? = null,
        val encryptedConnection: String? = null,
    ) : NamedLlmModel(modelId, LlmProvider.OPENAI, timeoutMillis)

    class Codex(
        modelId: String, val endpoints: CodexEndpoints, val serviceTier: String?, timeoutMillis: Long?,
    ) : NamedLlmModel(modelId, LlmProvider.CODEX, timeoutMillis)
}

class NamedLlmConfig(
    val models: Map<String, NamedLlmModel> = emptyMap(),
    private val cascades: Map<String, List<String>> = emptyMap(),
    val subagentModels: Set<String> = emptySet(),
    val summarization: NamedLlmModel.OpenAI? = null,
    val routing: ModelRouting? = null,
    val reasoningEfforts: Map<String, String> = emptyMap(),
    val codexEndpoints: CodexEndpoints = CodexEndpoints(),
) {
    // Resolve selectors once. Named routes retain their connection identity even with identical upstream IDs.
    val selections = models.mapValues { (id, model) -> listOf(RoutedModel(id, model.provider)) } +
        cascades.mapValues { (name, targets) ->
            val stages = targets.map { id ->
                models[id]?.let { RoutedModel(id, it.provider) } ?: run {
                    val builtin = findLLMModel(id)
                    require(id == id.trim() && builtin?.provider == LlmProvider.CODEX) { "Invalid target '$id' in cascade $name." }
                    RoutedModel(builtin.alias, builtin.provider)
                }
            }
            require(stages.isNotEmpty() && stages.distinct().size == stages.size) { "Cascade $name needs distinct stages." }
            stages
        }

    internal fun withModel(alias: String, model: NamedLlmModel.OpenAI): NamedLlmConfig =
        NamedLlmConfig(models + (alias to model), cascades, subagentModels, summarization, routing, reasoningEfforts, codexEndpoints)

    fun requiresCodex(name: String) = selections.getValue(name).all { it.provider == LlmProvider.CODEX }
}

/** Resolve and validate deployment routes once, before accepting requests. */
internal fun BackendConfigSource.loadNamedModels(): NamedLlmConfig {
    fun endpoint(key: String, default: String) = value(key, key)?.trim()?.takeIf(String::isNotEmpty)?.serverUrl() ?: default
    val defaults = CodexEndpoints()
    val endpoints = CodexEndpoints(endpoint("CODEX_BASE_URL", defaults.baseUrl), endpoint("CODEX_AUTH_BASE_URL", defaults.authBaseUrl))
    val path = value("SOUZ_LLM_CONFIG_FILE", "SOUZ_LLM_CONFIG_FILE") ?: return NamedLlmConfig(codexEndpoints = endpoints)
    val root = restJsonMapper.factory.createParser(Files.readString(Path.of(path))).use { parser ->
        parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        val node = restJsonMapper.readTree<JsonNode>(parser)
        require(node != null && parser.nextToken() == null) { "Expected one LLM configuration object." }
        node
    }
    root.fieldsOnly("openaiConnections", "models", "cascades", "subagentModels", "summarization", "routing", "reasoningEfforts")
    val connections = root.entries("openaiConnections").mapValues { (id, node) ->
        node.fieldsOnly("baseUrl", "apiKeyEnv")
        val url = node.text("baseUrl").serverUrl()
        val keyEnv = node.text("apiKeyEnv")
        url to requireNotNull(env(keyEnv)?.trim()?.takeIf(String::isNotEmpty)) {
            "Missing environment variable $keyEnv for connection $id."
        }
    }
    val models = root.entries("models").mapValues { (name, node) ->
        val id = node.text("modelId")
        val timeout = node["timeoutMs"]?.let {
            require(it.isIntegralNumber && it.canConvertToLong() && it.asLong() in 1..300_000L) {
                "timeoutMs for $name must be an integer from 1 to 300000."
            }
            it.asLong()
        }
        when (node["provider"]?.let { node.text("provider") }) {
            "codex" -> {
                node.fieldsOnly("provider", "modelId", "timeoutMs", "baseUrl", "authBaseUrl", "serviceTier")
                val tier = when (val value = node["serviceTier"]?.let { node.text("serviceTier") }) {
                    "fast" -> "priority"
                    null, "default", "priority", "ultrafast" -> value
                    else -> throw IllegalArgumentException("Invalid serviceTier for $name.")
                }
                val urls = CodexEndpoints(
                    node["baseUrl"]?.let { node.text("baseUrl").serverUrl() } ?: endpoints.baseUrl,
                    node["authBaseUrl"]?.let { node.text("authBaseUrl").serverUrl() } ?: endpoints.authBaseUrl,
                )
                NamedLlmModel.Codex(id, urls, tier, timeout)
            }
            null, "openai" -> {
                node.fieldsOnly("provider", "connection", "modelId", "parameters", "timeoutMs")
                val (url, key) = requireNotNull(connections[node.text("connection")]) { "Unknown connection for model $name." }
                val parameters = node["parameters"]?.also {
                    require(it.isObject && it.properties().none { field -> field.key in RESERVED_MODEL_PARAMETERS }) {
                        "Model parameters must be an object without request structure or token-limit overrides."
                    }
                }?.toString()
                NamedLlmModel.OpenAI(id, url, key, parameters, timeout)
            }
            else -> throw IllegalArgumentException("Invalid provider for $name.")
        }
    }
    val cascades = root.entries("cascades").mapValues { (name, targets) ->
        require(name !in models && targets.isArray && targets.all { it.isTextual }) { "Invalid cascade $name." }
        targets.map { it.textValue() }
    }
    val names = models.keys + cascades.keys
    for (name in names) {
        require(!isExternalModel(name)) { "Model name $name is reserved for personal connections." }
        require(resolveChatModel(name) is ModelResolution.Unknown) { "Model name $name conflicts with a built-in model." }
        require(name != value("OPENAI_MODEL", "OPENAI_MODEL")?.trim()) { "OPENAI_MODEL must not overlap named model selections." }
    }
    val reasoningEfforts = buildMap {
        root.entries("reasoningEfforts").forEach { (name, _) ->
            val key = if (models[name] is NamedLlmModel.Codex) name else {
                val builtin = requireNotNull(findLLMModel(name)) { "Unknown reasoningEfforts model $name." }
                require((builtin.provider == LlmProvider.OPENAI || builtin.provider == LlmProvider.CODEX) &&
                    builtin != LLMModel.OpenAICompatibleCustom) { "Model $name does not support configured reasoning effort." }
                builtin.alias
            }
            require(put(key, root["reasoningEfforts"].text(name)) == null) { "Duplicate reasoning effort for $key." }
        }
    }
    val subagents = root["subagentModels"]?.let { node ->
        require(node.isArray && node.all { it.isTextual }) { "subagentModels must be an array of model names." }
        node.mapTo(linkedSetOf()) { it.textValue() }.also { require(names.containsAll(it)) { "Unknown subagent model." } }
    }.orEmpty()
    val summary = root["summarization"]?.let {
        it.fieldsOnly("model")
        requireNotNull(models[it.text("model")] as? NamedLlmModel.OpenAI) { "Summarization requires a named OpenAI connection." }
    }
    val routing = root["routing"]?.let { node ->
        node.fieldsOnly("simple", "complex")
        fun target(name: String): RoutedModel {
            val target = requireNotNull(node[name]) { "routing.$name is required." }
            target.fieldsOnly("model")
            val id = target.text("model")
            val first = cascades[id]?.firstOrNull() ?: id
            models[first]?.let { return RoutedModel(id, it.provider) }
            val builtin = requireNotNull(findLLMModel(first)) { "Unknown routing.$name model $id." }
            require(builtin != LLMModel.OpenAICompatibleCustom) { "routing.$name cannot use $id; name a configured model instead." }
            return RoutedModel(if (id in cascades) id else builtin.alias, builtin.provider)
        }
        ModelRouting(target("simple"), target("complex"))
    }
    return NamedLlmConfig(models, cascades, subagents, summary, routing, reasoningEfforts, endpoints)
}

private fun String.serverUrl(): String {
    validateServerUri()
    return this
}

internal fun String.validateServerUri(): URI {
    val uri = requireNotNull(runCatching { URI(this) }.getOrNull()) { "Invalid server URL." }
    require((uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank() &&
        uri.userInfo == null && uri.query == null && uri.fragment == null &&
        (uri.port == -1 || uri.port in 1..65535)) { "Expected a server HTTP(S) URL without credentials, query or fragment." }
    return uri
}

private val RESERVED_MODEL_PARAMETERS = setOf(
    "model", "messages", "stream", "tools", "tool_choice", "max_tokens", "max_completion_tokens", "context_size",
)

private fun JsonNode.fieldsOnly(vararg names: String) {
    require(isObject && properties().all { it.key in names }) { "Expected LLM configuration fields ${names.toList()}." }
}

private fun JsonNode.entries(name: String): Map<String, JsonNode> = get(name)?.let { node ->
    require(node.isObject && node.properties().all { it.key.isNotBlank() && it.key == it.key.trim() }) {
        "$name must be an object with nonblank, trimmed names."
    }
    node.properties().associate { it.key to it.value }
}.orEmpty()

private fun JsonNode.text(name: String): String {
    val node = get(name)
    require(node != null && node.isTextual && node.textValue().isNotBlank() && node.textValue() == node.textValue().trim()) {
        "$name must be a nonblank, trimmed string."
    }
    return node.textValue()
}
