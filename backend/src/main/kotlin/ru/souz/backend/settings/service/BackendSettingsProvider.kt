package ru.souz.backend.settings.service

import com.fasterxml.jackson.module.kotlin.readValue
import java.util.Locale
import ru.souz.agent.AgentId
import ru.souz.agent.runtime.DEFAULT_SUBAGENT_TASK_TIMEOUT
import ru.souz.backend.config.NamedLlmConfig
import ru.souz.backend.config.isExternalModel
import ru.souz.backend.config.loadNamedModels
import ru.souz.backend.config.BackendConfigSource
import ru.souz.backend.config.SystemBackendConfigSource
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.common.supportsChatModel
import ru.souz.backend.settings.repository.BackendServerPreferenceStore
import ru.souz.backend.crypto.sha256Hex
import ru.souz.db.CodexCredentials
import ru.souz.db.DEFAULT_REQUEST_TIMEOUT_MILLIS
import ru.souz.db.SettingsProvider
import ru.souz.db.SUBAGENT_MODELS_JSON
import ru.souz.db.parseSubagentModels
import ru.souz.llms.EmbeddingsModel
import ru.souz.llms.LLMModel
import ru.souz.llms.LlmProvider
import ru.souz.llms.findLLMModel
import ru.souz.llms.restJsonMapper
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class BackendSettingsProvider(
    private val preferenceStore: BackendServerPreferenceStore,
    private val source: BackendConfigSource = SystemBackendConfigSource,
    val namedModels: NamedLlmConfig = source.loadNamedModels(),
) : SettingsProvider {
    override val subagentTaskTimeout: Duration = source.value(SUBAGENT_TASK_TIMEOUT_MS, SUBAGENT_TASK_TIMEOUT_MS)?.let { value ->
        requireNotNull(value.trim().toLongOrNull()?.milliseconds?.takeIf { it.isPositive() && it.isFinite() }) {
            "SUBAGENT_TASK_TIMEOUT_MS must be a positive integer of milliseconds representing a finite duration."
        }
    } ?: DEFAULT_SUBAGENT_TASK_TIMEOUT

    override val subagentModels: Map<String, LlmProvider> = parseSubagentModels(
        source.value(SUBAGENT_MODELS_JSON, SUBAGENT_MODELS_JSON),
        BackendLlmSupport.chatProviders,
    ).also { legacy ->
        require(legacy.keys.none(::isExternalModel)) { "Subagent IDs must not use personal connection names." }
        require(legacy.keys.intersect(namedModels.selections.keys).isEmpty()) { "SUBAGENT_MODELS_JSON IDs must not overlap named model selections." }
    } + namedModels.subagentModels.associateWith { namedModels.selections.getValue(it).first().provider }

    private val promptOverrides = mutableMapOf<Pair<AgentId, LLMModel>, String>()

    override var gigaChatKey: String? = configured("GIGA_KEY")
    override var qwenChatKey: String? = configured("QWEN_KEY")
    override var aiTunnelKey: String? = configured("AITUNNEL_KEY")
    override var anthropicKey: String? = configured("ANTHROPIC_API_KEY")
    override var openaiKey: String? = configured("OPENAI_API_KEY")
    override var openaiBaseUrl: String? = configured(OPENAI_BASE_URL)
    override var openaiModel: String? = configured(OPENAI_MODEL)?.also { require(!isExternalModel(it)) }
    override val openaiSummarizationApiKey: String? = namedModels.summarization?.apiKey ?: configured("OPENAI_SUMMARIZATION_API_KEY")
    override val openaiSummarizationBaseUrl: String? = namedModels.summarization?.baseUrl ?: configured("OPENAI_SUMMARIZATION_BASE_URL")
    override val openaiSummarizationModel: String? = namedModels.summarization?.modelId ?: configured("OPENAI_SUMMARIZATION_MODEL")
    override val openaiSummarizationParameters: String? = namedModels.summarization?.parameters?.let { parameters ->
        val defaults = configured("OPENAI_SUMMARIZATION_PARAMETERS")?.let {
            restJsonMapper.readValue<Map<String, Any?>>(it)
        }.orEmpty()
        restJsonMapper.writeValueAsString(defaults + restJsonMapper.readValue<Map<String, Any?>>(parameters))
    } ?: configured("OPENAI_SUMMARIZATION_PARAMETERS")
    internal val defaultLocale: Locale = if (configured(APP_LANGUAGE).equals("en", ignoreCase = true)) {
        Locale.US
    } else {
        Locale.forLanguageTag("ru-RU")
    }
    override var activeAgentId: AgentId = AgentId.fromStorageValue(configured(ACTIVE_AGENT_ID))
    override var useFewShotExamples: Boolean = configured(USE_FEW_SHOTS)?.toBooleanStrictOrNull() ?: false
    override var useStreaming: Boolean = configured(USE_STREAMING)?.toBooleanStrictOrNull()
        ?: configured(USE_GRPC_LEGACY)?.toBooleanStrictOrNull()
        ?: false
    override var requestTimeoutMillis: Long =
        configured(REQUEST_TIMEOUT_MILLIS)?.toLongOrNull() ?: DEFAULT_REQUEST_TIMEOUT_MILLIS
    override var contextSize: Int =
        source.value(CONTEXT_SIZE, CONTEXT_SIZE)?.let { value ->
            requireNotNull(value.trim().toIntOrNull()?.takeIf { it >= 24_000 }) {
                "CONTEXT_SIZE must be an integer of at least 24000 tokens."
            }
        } ?: 125_000
    override val summarizationMaxOutputTokens: Int =
        source.value(SUMMARIZATION_MAX_OUTPUT_TOKENS, SUMMARIZATION_MAX_OUTPUT_TOKENS)?.let { value ->
            requireNotNull(value.trim().toIntOrNull()?.takeIf { it > 0 }) {
                "$SUMMARIZATION_MAX_OUTPUT_TOKENS must be a positive integer."
            }
        } ?: super.summarizationMaxOutputTokens
    override var temperature: Float = configured(TEMPERATURE)?.toFloatOrNull() ?: 0.7f
    override var forbiddenFolders: List<String> = configured(FORBIDDEN_FOLDERS)
        ?.lines()
        ?.map(String::trim)
        ?.filter(String::isNotBlank)
        ?: DEFAULT_FORBIDDEN_FOLDERS
    override var embeddingsModel: EmbeddingsModel = configured(EMBEDDINGS_MODEL)
        ?.let { value ->
            EmbeddingsModel.entries.firstOrNull {
                it.name.equals(value, ignoreCase = true) || it.alias.equals(value, ignoreCase = true)
            }
        }
        ?: EmbeddingsModel.GigaEmbeddings
    override val codexEndpoints = namedModels.codexEndpoints
    override var codexCredentials: CodexCredentials?
        get() {
            val stored = preferenceStore.codexState
            val rejected = stored[REJECTED_FINGERPRINT]
            if (rejected != null && rejected == deploymentFingerprint()) return null
            val useDeployment = stored.isEmpty() || rejected != null
            fun field(key: String) = if (useDeployment) configured(key) else stored[key]?.takeIf(String::isNotBlank)
            return CodexCredentials(
                field(CODEX_ACCESS_TOKEN) ?: return null,
                field(CODEX_REFRESH_TOKEN) ?: return null,
                field(CODEX_ACCOUNT_ID) ?: return null,
                field(CODEX_EXPIRES_AT)?.toLongOrNull() ?: return null,
            )
        }
        set(value) {
            preferenceStore.codexState = if (value == null) {
                mapOf(REJECTED_FINGERPRINT to deploymentFingerprint())
            } else mapOf(
                CODEX_ACCESS_TOKEN to value.accessToken, CODEX_REFRESH_TOKEN to value.refreshToken,
                CODEX_ACCOUNT_ID to value.accountId, CODEX_EXPIRES_AT to value.expiresAt.toString(),
            )
        }

    private fun deploymentFingerprint() = configured(CODEX_REFRESH_TOKEN).orEmpty().sha256Hex()

    internal val configuredChatModel: LLMModel? = configured(GIGA_MODEL)
        ?.let(::findLLMModel)
        ?.takeIf { supportsChatModel(it) }

    // Resolving the automatic default can read stored Codex credentials.
    private val initialChatModel by lazy { configuredChatModel ?: defaultLlmModel() }
    private var chatModelOverride: LLMModel? = null

    override var gigaModel: LLMModel
        get() = chatModelOverride ?: initialChatModel
        set(value) {
            chatModelOverride = value.takeIf { supportsChatModel(it) } ?: defaultLlmModel()
        }

    override fun getSystemPromptForAgentModel(agentId: AgentId, model: LLMModel): String? {
        val key = agentId to model
        return promptOverrides[key] ?: configured("${SYSTEM_PROMPT}_${agentId.storageValue}_${model.name}")
    }

    override fun setSystemPromptForAgentModel(agentId: AgentId, model: LLMModel, prompt: String?) {
        val key = agentId to model
        if (prompt.isNullOrBlank()) {
            promptOverrides.remove(key)
        } else {
            promptOverrides[key] = prompt
        }
    }

    private fun configured(envKey: String, propertyKey: String = envKey): String? =
        source.value(envKey = envKey, propertyKey = propertyKey)
            ?.trim()
            ?.takeIf(String::isNotEmpty)

    private fun defaultLlmModel(): LLMModel = BackendLlmSupport.defaultModelOrder
        .firstOrNull { supportsChatModel(it) && hasKey(it.provider) }
        ?: BackendLlmSupport.fallbackChatModel

    private companion object {
        const val OPENAI_BASE_URL = "OPENAI_BASE_URL"
        const val OPENAI_MODEL = "OPENAI_MODEL"
        const val CODEX_ACCESS_TOKEN = "CODEX_ACCESS_TOKEN"
        const val CODEX_REFRESH_TOKEN = "CODEX_REFRESH_TOKEN"
        const val CODEX_ACCOUNT_ID = "CODEX_ACCOUNT_ID"
        const val CODEX_EXPIRES_AT = "CODEX_EXPIRES_AT"
        const val REJECTED_FINGERPRINT = "rejectedDeploymentSha256"
        const val APP_LANGUAGE = "APP_LANGUAGE"
        const val USE_FEW_SHOTS = "USE_FEW_SHOTS"
        const val USE_STREAMING = "USE_STREAMING"
        const val USE_GRPC_LEGACY = "USE_GRPC"
        const val SYSTEM_PROMPT = "SYSTEM_PROMPT"
        const val ACTIVE_AGENT_ID = "ACTIVE_AGENT_ID"
        const val GIGA_MODEL = "GIGA_MODEL"
        const val REQUEST_TIMEOUT_MILLIS = "REQUEST_TIMEOUT_MILLIS"
        const val SUMMARIZATION_MAX_OUTPUT_TOKENS = "SUMMARIZATION_MAX_OUTPUT_TOKENS"
        const val CONTEXT_SIZE = "CONTEXT_SIZE"
        const val SUBAGENT_TASK_TIMEOUT_MS = "SUBAGENT_TASK_TIMEOUT_MS"
        const val TEMPERATURE = "TEMPERATURE"
        const val FORBIDDEN_FOLDERS = "FORBIDDEN_FOLDERS"
        const val EMBEDDINGS_MODEL = "EMBEDDINGS_MODEL"
        val DEFAULT_FORBIDDEN_FOLDERS = listOf(
            "~/Library/",
            "~/.bash_history",
            "~/.zsh_history",
            "~/.zprofile",
            "~/.zshenv",
            "~/.bashprofile",
            "~/.ssh",
        )
    }
}
