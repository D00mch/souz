package ru.souz.ui.settings

import ru.souz.agent.AgentId
import ru.souz.agent.session.GraphSession
import ru.souz.db.DEFAULT_REQUEST_TIMEOUT_MILLIS
import ru.souz.llms.EmbeddingsModel
import ru.souz.llms.DEFAULT_MAX_TOKENS
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMResponse
import ru.souz.llms.VoiceRecognitionModel
import ru.souz.ui.VMEvent
import ru.souz.ui.VMSideEffect
import ru.souz.ui.VMState
import ru.souz.ui.ThemeMode
import ru.souz.ui.common.ApiKeyField
import ru.souz.ui.common.ApiKeyProvider
import ru.souz.ui.common.LocalModelDownloadPromptUi
import ru.souz.ui.common.LocalModelDownloadStateUi
import org.jetbrains.compose.resources.StringResource
import souz.sharedui.generated.resources.Res
import souz.sharedui.generated.resources.*



sealed interface CodexOAuthUiState {
    object Idle : CodexOAuthUiState
    data class AwaitingUserCode(val userCode: String) : CodexOAuthUiState
    object Polling : CodexOAuthUiState
    object Done : CodexOAuthUiState
    data class Error(val message: String) : CodexOAuthUiState
}

enum class SettingsSubScreen {
    MAIN, SESSIONS, VISUALIZATION, FOLDERS, TELEGRAM
}

enum class TelegramAuthStepUi {
    INITIALIZING,
    PHONE,
    CODE,
    PASSWORD,
    CONNECTED,
    LOGGING_OUT,
    ERROR,
}

enum class SettingsSection(val title: StringResource, val icon: String? = null) {
    MODELS(Res.string.settings_section_models),
    GENERAL(Res.string.settings_section_general),
    KEYS(Res.string.settings_section_keys),
    FUNCTIONS(Res.string.settings_section_functions),
    SECURITY(Res.string.settings_section_security),
    SUPPORT(Res.string.settings_section_support)
}

data class SettingsState(
    val apiKeyFields: Map<ApiKeyField, ApiKeyFieldState> = emptyMap(),
    val codexConnected: Boolean = false,
    val codexOAuthState: CodexOAuthUiState = CodexOAuthUiState.Idle,
    val availableApiKeyFields: Set<ApiKeyField> = emptySet(),
    val availableApiKeyProviders: List<ApiKeyProvider> = emptyList(),
    val supportsVoiceRecognitionApiKeys: Boolean = false,
    val configuredKeysCount: Int = 0,
    val openaiBaseUrl: String = "",
    val openaiModel: String = "",
    val mcpServersJson: String = "",
    val useFewShotExamples: Boolean = false,
    val useStreaming: Boolean = false,
    val notificationSoundEnabled: Boolean = true,
    val voiceInputReviewEnabled: Boolean = false,
    val useEnglishVersion: Boolean = false,
    val useEnglishInterface: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val safeModeEnabled: Boolean = false,
    val activeAgentId: AgentId = AgentId.default,
    val availableAgents: List<AgentId> = AgentId.entries,
    val gigaModel: LLMModel = LLMModel.Max,
    val ambientAnalysisModel: LLMModel = LLMModel.LocalQwen3_4B_Instruct_2507,
    val embeddingsModel: EmbeddingsModel = EmbeddingsModel.GigaEmbeddings,
    val voiceRecognitionModel: VoiceRecognitionModel = VoiceRecognitionModel.PolzaGigaAm,
    val availableLlmModels: List<LLMModel> = emptyList(),
    val availableAmbientAnalysisModels: List<LLMModel> = emptyList(),
    val availableEmbeddingsModels: List<EmbeddingsModel> = emptyList(),
    val availableVoiceRecognitionModels: List<VoiceRecognitionModel> = emptyList(),
    val canInstallWindowsSpeech: Boolean = false,
    val isInstallingWindowsSpeech: Boolean = false,
    val systemPrompt: String = "",
    val requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS,
    val requestTimeoutInput: String = DEFAULT_REQUEST_TIMEOUT_MILLIS.toString(),
    val contextSize: Int = DEFAULT_MAX_TOKENS,
    val contextSizeInput: String = DEFAULT_MAX_TOKENS.toString(),
    val temperature: Float = 0.7f,
    val temperatureInput: String = "0.7",
    val supportEmail: String = DEFAULT_SUPPORT_EMAIL,
    val isSendingLogs: Boolean = false,
    val sendLogsMessage: String? = null,
    val sendLogsPath: String? = null,
    val showClearLocalCachesConfirmation: Boolean = false,
    val isClearingLocalCaches: Boolean = false,
    val clearLocalCachesMessage: String? = null,
    val isBalanceLoading: Boolean = false,
    val balance: List<LLMResponse.BalanceItem> = emptyList(),
    val balanceError: String? = null,
    val microsoftAccount: ru.souz.ui.host.MicrosoftAccountStatus? = null,
    val microsoftAccountBusy: Boolean = false,
    val microsoftAccountError: String? = null,
    val defaultCalendar: String? = null,
    val availableCalendars: List<String> = emptyList(),
    val isLoadingCalendars: Boolean = false,
    val voiceSpeed: Int = DEFAULT_VOICE_SPEED,
    val voiceSpeedInput: String = DEFAULT_VOICE_SPEED.toString(),

    // Telegram auth wizard
    val telegramPhoneInput: String = "",
    val telegramCodeInput: String = "",
    val telegramPasswordInput: String = "",
    val telegramAuthStep: TelegramAuthStepUi = TelegramAuthStepUi.INITIALIZING,
    val telegramActiveSessionPhone: String? = null,
    val telegramCodeHint: String? = null,
    val telegramPasswordHint: String? = null,
    val telegramAuthBusy: Boolean = false,
    val telegramOperationBusy: Boolean = false,
    val telegramAuthError: String? = null,
    val telegramAuthInfo: String? = null,
    val isTelegramSupported: Boolean = true,
    val isTelegramBotActive: Boolean = false,
    val showBotDeleteConfirmation: Boolean = false,
    val botNameToDelete: String? = null,
    val showAgentSwitchConfirmation: Boolean = false,
    val pendingAgentId: AgentId? = null,
    val localModelDownloadPrompt: LocalModelDownloadPromptUi? = null,
    val localModelDownloadState: LocalModelDownloadStateUi? = null,
    
    // Graph Logs
    val currentScreen: SettingsSubScreen = SettingsSubScreen.MAIN,
    val graphSessions: List<GraphSession> = emptyList(),
    val selectedSession: GraphSession? = null,

    val activeSection: SettingsSection = SettingsSection.MODELS,
): VMState

sealed interface SettingsEvent : VMEvent {
    object EscapePressed : SettingsEvent
    object GoToMain : SettingsEvent
    object OpenTools : SettingsEvent
    object RefreshFromProvider : SettingsEvent
    data class InputApiKey(val field: ApiKeyField, val value: String): SettingsEvent
    data class InputOpenAiBaseUrl(val value: String) : SettingsEvent
    data class InputOpenAiModel(val value: String) : SettingsEvent
    data class ToggleApiKeyVisibility(val field: ApiKeyField) : SettingsEvent
    object StartCodexOAuth : SettingsEvent
    object CancelCodexOAuth : SettingsEvent
    object DisconnectCodex : SettingsEvent
    data class OpenProviderLink(val provider: ApiKeyProvider): SettingsEvent
    data class InputMcpServersJson(val json: String): SettingsEvent
    data class InputUseFewShotExamples(val enabled: Boolean): SettingsEvent
    data class InputUseStreaming(val enabled: Boolean): SettingsEvent
    data class InputNotificationSoundEnabled(val enabled: Boolean): SettingsEvent
    data class InputVoiceInputReviewEnabled(val enabled: Boolean): SettingsEvent
    data class InputUseEnglishVersion(val enabled: Boolean): SettingsEvent
    data class InputUseEnglishInterface(val enabled: Boolean): SettingsEvent
    data class SelectThemeMode(val mode: ThemeMode) : SettingsEvent
    data class InputSafeModeEnabled(val enabled: Boolean): SettingsEvent
    data class SelectAgent(val agentId: AgentId): SettingsEvent
    object ConfirmAgentSwitch : SettingsEvent
    object CancelAgentSwitch : SettingsEvent
    data class SelectModel(val model: LLMModel): SettingsEvent
    data class SelectAmbientAnalysisModel(val model: LLMModel): SettingsEvent
    object ConfirmLocalModelDownload : SettingsEvent
    object CancelLocalModelDownload : SettingsEvent
    data class SelectEmbeddingsModel(val model: EmbeddingsModel): SettingsEvent
    data class SelectVoiceRecognitionModel(val model: VoiceRecognitionModel): SettingsEvent
    object InstallWindowsSpeech : SettingsEvent
    object CancelWindowsSpeechInstall : SettingsEvent
    data class InputRequestTimeoutMillis(val millis: String) : SettingsEvent
    data class InputContextSize(val size: String) : SettingsEvent
    data class InputTemperature(val temperature: String) : SettingsEvent
    data class InputSupportEmail(val email: String): SettingsEvent
    data class InputSystemPrompt(val prompt: String): SettingsEvent
    data class InputVoiceSpeed(val speed: String): SettingsEvent
    data class InputTelegramPhone(val value: String): SettingsEvent
    data class InputTelegramCode(val value: String): SettingsEvent
    data class InputTelegramPassword(val value: String): SettingsEvent
    object SubmitTelegramPhone : SettingsEvent
    object SubmitTelegramCode : SettingsEvent
    object SubmitTelegramPassword : SettingsEvent
    object RequestTelegramCodeAgain : SettingsEvent
    object RestartTelegramAuth : SettingsEvent
    object TelegramLogout : SettingsEvent
    object ChooseVoice : SettingsEvent
    object ResetSystemPrompt: SettingsEvent
    object SendLogsToSupport: SettingsEvent
    object ClearLocalCaches : SettingsEvent
    object ConfirmClearLocalCaches : SettingsEvent
    object CancelClearLocalCaches : SettingsEvent
    object OpenPrivacyPolicy: SettingsEvent
    object RefreshBalance: SettingsEvent
    data class SelectDefaultCalendar(val name: String?) : SettingsEvent
    object ConnectMicrosoft : SettingsEvent
    object DisconnectMicrosoft : SettingsEvent
    object FetchCalendars : SettingsEvent
    
    // Graph Logs
    object OpenGraphSessions : SettingsEvent
    data class OpenGraphVisualization(val sessionId: String) : SettingsEvent
    object BackToSettings : SettingsEvent
    object BackToSessions : SettingsEvent
    object OpenFoldersManagement : SettingsEvent
    object OpenTelegramSettings : SettingsEvent
    object CreateControlBot : SettingsEvent
    object DisconnectTelegramBot : SettingsEvent
    object ConfirmDisconnectTelegramBot : SettingsEvent
    object CancelDisconnectTelegramBot : SettingsEvent
    
    data class SelectSettingsSection(val section: SettingsSection): SettingsEvent
}

sealed interface SettingsEffect : VMSideEffect {
    object CloseScreen: SettingsEffect
    object OpenTools: SettingsEffect
    object NotifyOnSystemPrompt: SettingsEffect
    data class ShowSnackbar(val message: String): SettingsEffect
}

const val DEFAULT_SUPPORT_EMAIL = "arturdumchev@yandex.ru"
const val DEFAULT_VOICE_SPEED = 230
