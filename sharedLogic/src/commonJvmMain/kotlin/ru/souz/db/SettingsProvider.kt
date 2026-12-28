package ru.souz.db

import ru.souz.agent.spi.AgentSettingsProvider
import ru.souz.llms.codex.CodexEndpoints
import ru.souz.llms.EmbeddingsModel
import ru.souz.llms.LLMModel
import ru.souz.llms.LlmProvider
import ru.souz.llms.LocalModelAvailability
import ru.souz.llms.automaticChatModels
import ru.souz.llms.VoiceRecognitionModel
import ru.souz.llms.VoiceRecognitionProvider

const val REGION_RU = "ru"
const val REGION_EN = "en"
const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 400_000L

/** Read and rotate one login at a time. Never include tokens in a generated toString. */
class CodexCredentials(val accessToken: String, val refreshToken: String, val accountId: String, val expiresAt: Long)

interface SettingsProvider : AgentSettingsProvider {
    val subagentModels: Map<String, LlmProvider> get() = emptyMap()

    override fun executionModelId(model: LLMModel): String =
        if (model == LLMModel.OpenAICompatibleCustom) {
            openaiModel?.trim()?.takeIf(String::isNotEmpty) ?: model.alias
        } else model.alias

    var gigaChatKey: String?
    var qwenChatKey: String?
    var aiTunnelKey: String?
    var anthropicKey: String?
    var openaiKey: String?
    var openaiBaseUrl: String?
    var openaiModel: String?
    val openaiSummarizationApiKey: String? get() = null
    val openaiSummarizationBaseUrl: String? get() = null
    val openaiSummarizationModel: String? get() = null
    val openaiSummarizationParameters: String? get() = null
    val codexEndpoints: CodexEndpoints get() = CodexEndpoints()
    var codexCredentials: CodexCredentials?
    var polzaApiKey: String?
    var supportEmail: String?
    override var regionProfile: String
    var ambientAnalysisModel: LLMModel
    var useFewShotExamples: Boolean
    var notificationSoundEnabled: Boolean
    var voiceInputReviewEnabled: Boolean
    var safeModeEnabled: Boolean
    var needsOnboarding: Boolean
    var onboardingCompleted: Boolean
    var requestTimeoutMillis: Long
    var initialWindowWidthDp: Int
    var initialWindowHeightDp: Int
    var forbiddenFolders: List<String>
    var embeddingsModel: EmbeddingsModel
    var voiceRecognitionModel: VoiceRecognitionModel
    var mcpServersJson: String?
    var mcpServersFile: String?

    fun hasKey(provider: LlmProvider): Boolean = when (provider) {
        LlmProvider.GIGA -> !gigaChatKey.isNullOrBlank()
        LlmProvider.QWEN -> !qwenChatKey.isNullOrBlank()
        LlmProvider.AI_TUNNEL -> !aiTunnelKey.isNullOrBlank()
        LlmProvider.ANTHROPIC -> !anthropicKey.isNullOrBlank()
        LlmProvider.OPENAI -> !openaiKey.isNullOrBlank()
        LlmProvider.LOCAL -> true
        LlmProvider.CODEX -> codexCredentials != null
    }

    fun hasKey(provider: VoiceRecognitionProvider): Boolean = when (provider) {
        VoiceRecognitionProvider.POLZA -> !polzaApiKey.isNullOrBlank()
        VoiceRecognitionProvider.AI_TUNNEL -> !aiTunnelKey.isNullOrBlank()
        VoiceRecognitionProvider.OPENAI -> !openaiKey.isNullOrBlank()
        VoiceRecognitionProvider.LOCAL_MACOS, VoiceRecognitionProvider.LOCAL_WINDOWS -> true
    }
}

fun SettingsProvider.defaultChatModel(localModels: LocalModelAvailability): LLMModel? =
    localModels.automaticChatModels(openaiModel).firstOrNull { hasKey(it.provider) }
