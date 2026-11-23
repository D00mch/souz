package ru.souz.ui.settings

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance
import org.kodein.di.instanceOrNull
import org.slf4j.LoggerFactory
import ru.souz.agent.AgentFacade
import ru.souz.agent.session.GraphSessionRepository
import ru.souz.db.REGION_EN
import ru.souz.db.REGION_RU
import ru.souz.db.SettingsProvider
import ru.souz.db.defaultChatModel
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMResponse
import ru.souz.llms.LocalModelAvailability
import ru.souz.llms.LlmProvider
import ru.souz.llms.VoiceRecognitionModel
import ru.souz.llms.VoiceRecognitionProvider
import ru.souz.llms.codex.CodexOAuthService
import ru.souz.llms.codex.CodexOAuthState
import ru.souz.ui.BaseViewModel
import ru.souz.ui.common.ApiKeyField
import ru.souz.ui.common.usecases.ApiKeyAvailabilityUseCase
import ru.souz.ui.host.CalendarListProvider
import ru.souz.ui.host.ExternalLinkOpener
import ru.souz.ui.host.LocalModelUiHost
import ru.souz.ui.host.LocalCacheCleaner
import ru.souz.ui.host.PrivacyPolicyOpener
import ru.souz.ui.host.SettingsHostPreferences
import ru.souz.ui.host.SupportLogService
import ru.souz.ui.host.TelegramHostAuthStep
import ru.souz.ui.host.TelegramSettingsHost
import ru.souz.ui.host.UiSpeechPlayer
import ru.souz.ui.settings.SettingsEvent.*
import souz.sharedui.generated.resources.Res
import souz.sharedui.generated.resources.*
import org.jetbrains.compose.resources.getString

class SettingsViewModel(
    override val di: DI,
    private val settingsDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) : BaseViewModel<SettingsState, SettingsEvent, SettingsEffect>(), DIAware {

    private val l = LoggerFactory.getLogger(SettingsViewModel::class.java)
    private val keysProvider: SettingsProvider by di.instance()
    private val localModels: LocalModelAvailability by di.instance()
    private val localModelUiHost: LocalModelUiHost by di.instance()
    private val apiKeyAvailabilityUseCase: ApiKeyAvailabilityUseCase by di.instance()
    private val chatApi: LLMChatAPI by di.instance()
    private val agentFacade: AgentFacade by di.instance()
    private val sessionRepository: GraphSessionRepository by di.instance()
    private val telegramSettingsHost: TelegramSettingsHost by di.instance()
    private val calendarListProvider: CalendarListProvider by di.instance()
    private val microsoftAccountHost: ru.souz.ui.host.MicrosoftAccountHost? by di.instanceOrNull()
    private var microsoftAccountJob: Job? = null
    private val windowsSpeechModel: ru.souz.ui.host.WindowsSpeechModelHost? by di.instanceOrNull()
    private var windowsSpeechInstall: Job? = null
    private val supportLogService: SupportLogService by di.instance()
    private val localCacheCleaner: LocalCacheCleaner by di.instance()
    private val privacyPolicyOpener: PrivacyPolicyOpener by di.instance()
    private val settingsHostPreferences: SettingsHostPreferences by di.instance()
    private val externalLinkOpener: ExternalLinkOpener by di.instance()
    private val speechPlayer: UiSpeechPlayer by di.instance()
    private val pendingKeyDrafts = mutableMapOf<ApiKeyField, String>()
    private val pendingKeySaveJobs = mutableMapOf<ApiKeyField, Job>()
    private val pendingTextSettingDrafts = mutableMapOf<DeferredTextSetting, String>()
    private val pendingTextSettingSaveJobs = mutableMapOf<DeferredTextSetting, Job>()
    private val codexOAuthService: CodexOAuthService by di.instance()
    private var codexOAuthJob: Job? = null
    private var localModelDownloadJob: Job? = null
    private var localModelPreloadJob: Job? = null
    private var pendingLocalModelSelectionTarget = LocalModelSelectionTarget.AGENT

    init {
        microsoftAccountHost?.let { host ->
            viewModelScope.launch(settingsDispatcher) {
                val status = host.status()
                setState { copy(microsoftAccount = status) }
            }
        }
        viewModelScope.launch {
            settingsHostPreferences.themeMode.collectLatest { themeMode ->
                setState { copy(themeMode = themeMode) }
            }
        }
        viewModelScope.launch(settingsDispatcher) {
            val host = telegramSettingsHost
            val isSupported = host.isSupported()
            val isBotActive = host.isControlBotActive()
            setState {
                copy(
                    isTelegramSupported = isSupported,
                    isTelegramBotActive = isBotActive,
                )
            }
            host.authState.collectLatest { auth ->
                setState {
                    copy(
                        telegramAuthStep = when (auth.step) {
                            TelegramHostAuthStep.INITIALIZING -> TelegramAuthStepUi.INITIALIZING
                            TelegramHostAuthStep.PHONE -> TelegramAuthStepUi.PHONE
                            TelegramHostAuthStep.CODE -> TelegramAuthStepUi.CODE
                            TelegramHostAuthStep.PASSWORD -> TelegramAuthStepUi.PASSWORD
                            TelegramHostAuthStep.CONNECTED -> TelegramAuthStepUi.CONNECTED
                            TelegramHostAuthStep.LOGGING_OUT -> TelegramAuthStepUi.LOGGING_OUT
                            TelegramHostAuthStep.ERROR -> TelegramAuthStepUi.ERROR
                        },
                        telegramActiveSessionPhone = auth.activePhoneMasked,
                        telegramCodeHint = auth.codeHint,
                        telegramPasswordHint = auth.passwordHint,
                        telegramAuthBusy = auth.isBusy,
                        telegramAuthError = auth.errorMessage,
                        telegramAuthInfo = if (
                            auth.errorMessage != null || auth.step == TelegramHostAuthStep.CONNECTED
                        ) null else telegramAuthInfo,
                        telegramCodeInput = if (auth.step == TelegramHostAuthStep.CONNECTED) "" else telegramCodeInput,
                        telegramPasswordInput = if (auth.step == TelegramHostAuthStep.CONNECTED) "" else telegramPasswordInput,
                    )
                }
            }
        }
    }

    override fun initialState(): SettingsState = SettingsState()

    override suspend fun handleEvent(event: SettingsEvent) {
        l.debug("handleEvent: {}", event)
        when(event) {
            EscapePressed -> handleEscapePressed()
            is InputApiKey -> handleDeferredKeyInput(event.field, event.value)
            is InputOpenAiBaseUrl -> {
                handleDeferredTextSettingInput(DeferredTextSetting.OPENAI_BASE_URL, event.value)
            }
            is InputOpenAiModel -> {
                handleDeferredTextSettingInput(DeferredTextSetting.OPENAI_MODEL, event.value)
            }
            is OpenProviderLink -> {
                externalLinkOpener.open(event.provider.url)
                    .onFailure { error ->
                        viewModelScope.launch {
                            send(SettingsEffect.ShowSnackbar(error.message ?: event.provider.url))
                        }
                    }
            }
            is InputMcpServersJson -> {
                handleDeferredTextSettingInput(DeferredTextSetting.MCP_SERVERS_JSON, event.json)
            }
            is InputUseFewShotExamples -> {
                keysProvider.useFewShotExamples = event.enabled
                setState { copy(useFewShotExamples = event.enabled) }
            }
            is InputUseStreaming -> {
                keysProvider.useStreaming = event.enabled
                setState { copy(useStreaming = event.enabled) }
                fetchBalance()
            }
            is InputNotificationSoundEnabled -> {
                keysProvider.notificationSoundEnabled = event.enabled
                setState { copy(notificationSoundEnabled = event.enabled) }
            }
            is InputVoiceInputReviewEnabled -> {
                keysProvider.voiceInputReviewEnabled = event.enabled
                setState { copy(voiceInputReviewEnabled = event.enabled) }
            }
            is InputUseEnglishVersion -> {
                val newLanguage = if (event.enabled) REGION_EN else REGION_RU
                if (keysProvider.regionProfile != newLanguage) {
                    keysProvider.regionProfile = newLanguage
                    flushPendingSystemPromptSave()
                    refreshFromProvider()
                    fetchBalance()
                }
            }
            is InputUseEnglishInterface -> {
                settingsHostPreferences.useEnglishInterface = event.enabled
                setState { copy(useEnglishInterface = event.enabled) }
            }
            is SelectThemeMode -> {
                settingsHostPreferences.setThemeMode(event.mode)
            }
            is ToggleApiKeyVisibility -> toggleApiKeyVisibility(event.field)
            StartCodexOAuth -> {
                codexOAuthJob?.cancel()
                codexOAuthJob = viewModelScope.launch {
                    codexOAuthService.oauthState.collect { oauthState ->
                        val uiState = oauthState.toUiState()
                        setState { copy(codexOAuthState = uiState) }
                        if (oauthState is CodexOAuthState.Success || oauthState is CodexOAuthState.Error) {
                            if (oauthState is CodexOAuthState.Success) refreshFromProvider()
                        }
                    }
                }
                codexOAuthService.launchFlow(viewModelScope)
            }
            CancelCodexOAuth -> {
                codexOAuthService.cancelFlow()
                codexOAuthJob?.cancel()
                codexOAuthJob = null
                setState { copy(codexOAuthState = CodexOAuthUiState.Idle) }
            }
            DisconnectCodex -> {
                keysProvider.codexCredentials = null
                viewModelScope.launch { refreshFromProvider() }
                setState { copy(codexConnected = false, codexOAuthState = CodexOAuthUiState.Idle) }
            }
            is InputSafeModeEnabled -> {
                keysProvider.safeModeEnabled = event.enabled
                setState { copy(safeModeEnabled = event.enabled) }
            }
            is SelectAgent -> {
                if (event.agentId == currentState.activeAgentId) return
                setState { copy(showAgentSwitchConfirmation = true, pendingAgentId = event.agentId) }
            }
            ConfirmAgentSwitch -> {
                flushPendingSystemPromptSave()
                val targetAgent = currentState.pendingAgentId ?: return
                agentFacade.setActiveAgent(targetAgent)
                setState {
                    copy(
                        showAgentSwitchConfirmation = false,
                        pendingAgentId = null,
                        activeAgentId = targetAgent,
                        systemPrompt = agentFacade.currentContext.value.systemPrompt,
                    )
                }
            }
            CancelAgentSwitch -> {
                setState { copy(showAgentSwitchConfirmation = false, pendingAgentId = null) }
            }
            is SelectModel -> {
                if (event.model !in currentState.availableLlmModels) return
                val downloadPrompt = localModelUiHost.downloadPromptFor(event.model)
                if (downloadPrompt != null) {
                    pendingLocalModelSelectionTarget = LocalModelSelectionTarget.AGENT
                    setState {
                        copy(
                            localModelDownloadPrompt = downloadPrompt,
                            localModelDownloadState = null,
                        )
                    }
                    return
                }
                applySelectedModel(event.model)
            }
            is SelectAmbientAnalysisModel -> {
                if (event.model !in currentState.availableAmbientAnalysisModels) return
                val downloadPrompt = localModelUiHost.downloadPromptFor(event.model)
                if (downloadPrompt != null) {
                    pendingLocalModelSelectionTarget = LocalModelSelectionTarget.AMBIENT_ANALYSIS
                    setState {
                        copy(
                            localModelDownloadPrompt = downloadPrompt,
                            localModelDownloadState = null,
                        )
                    }
                    return
                }
                applySelectedAmbientAnalysisModel(event.model)
            }
            ConfirmLocalModelDownload -> confirmLocalModelDownload()
            CancelLocalModelDownload -> cancelLocalModelDownload()
            is SelectEmbeddingsModel -> {
                if (event.model !in currentState.availableEmbeddingsModels) return
                val currentModel = keysProvider.embeddingsModel
                keysProvider.embeddingsModel = event.model
                val effectiveModel = keysProvider.embeddingsModel
                if (currentModel != effectiveModel) {
                    localModelUiHost.rebuildIndex(viewModelScope, ioDispatchers)
                }
                setState { copy(embeddingsModel = effectiveModel) }
            }
            InstallWindowsSpeech -> installWindowsSpeech()
            CancelWindowsSpeechInstall -> windowsSpeechInstall?.cancel()
            is SelectVoiceRecognitionModel -> {
                if (event.model !in currentState.availableVoiceRecognitionModels) return
                keysProvider.voiceRecognitionModel = event.model
                setState { copy(voiceRecognitionModel = event.model) }
            }
            is InputRequestTimeoutMillis -> {
                val normalized = event.millis.filter { it.isDigit() }
                val newTimeout = normalized.toLongOrNull()
                if (newTimeout != null) {
                    keysProvider.requestTimeoutMillis = newTimeout
                }
                setState {
                    copy(
                        requestTimeoutInput = normalized,
                        requestTimeoutMillis = newTimeout ?: requestTimeoutMillis
                    )
                }
            }
            is InputContextSize -> {
                val normalized = event.size.filter { it.isDigit() }
                val newContextSize = normalized.toIntOrNull()?.takeIf { it > 0 }
                if (newContextSize != null) {
                    keysProvider.contextSize = newContextSize
                    agentFacade.setContextSize(newContextSize)
                }
                setState {
                    copy(
                        contextSizeInput = normalized,
                        contextSize = newContextSize ?: contextSize
                    )
                }
            }
            is InputTemperature -> {
                val normalized = event.temperature.replace(',', '.')
                    .filter { it.isDigit() || it == '.' }
                val newTemperature = normalized.toFloatOrNull()
                if (newTemperature != null) {
                    keysProvider.temperature = newTemperature
                    agentFacade.setTemperature(newTemperature)
                }
                setState {
                    copy(
                        temperatureInput = normalized,
                        temperature = newTemperature ?: temperature
                    )
                }
            }
            is InputSupportEmail -> {
                handleDeferredTextSettingInput(DeferredTextSetting.SUPPORT_EMAIL, event.email)
            }
            is InputSystemPrompt -> {
                handleDeferredTextSettingInput(DeferredTextSetting.SYSTEM_PROMPT, event.prompt)
            }
            is InputVoiceSpeed -> {
                val normalized = event.speed.filter { it.isDigit() }
                val newSpeed = normalized.toIntOrNull()
                if (newSpeed != null) {
                    settingsHostPreferences.voiceSpeed = newSpeed
                }
                setState { copy(voiceSpeedInput = normalized, voiceSpeed = newSpeed ?: voiceSpeed) }
            }
            is InputTelegramPhone -> setState {
                copy(
                    telegramPhoneInput = event.value.filter { it.isDigit() || it == '+' },
                    telegramAuthError = null,
                    telegramAuthInfo = null,
                )
            }
            is InputTelegramCode -> setState {
                copy(telegramCodeInput = event.value, telegramAuthError = null, telegramAuthInfo = null)
            }
            is InputTelegramPassword -> setState {
                copy(telegramPasswordInput = event.value, telegramAuthError = null, telegramAuthInfo = null)
            }
            SubmitTelegramPhone -> submitTelegramPhone()
            SubmitTelegramCode -> submitTelegramCode()
            SubmitTelegramPassword -> submitTelegramPassword()
            RequestTelegramCodeAgain -> requestTelegramCodeAgain()
            RestartTelegramAuth -> restartTelegramAuth()
            TelegramLogout -> telegramLogout()
            RefreshFromProvider -> {
                flushPendingTextSettingSaves()
                flushPendingKeySaves()
                refreshFromProvider()
                fetchBalance()
            }
            ChooseVoice -> {
                runCatching { speechPlayer.chooseVoice() }
                    .onFailure { l.warn("Failed to open voice settings", it) }
            }
            ResetSystemPrompt -> {
                cancelPendingSystemPromptSave()
                agentFacade.resetSystemPrompt()
                send(SettingsEffect.NotifyOnSystemPrompt)
                setState { copy(systemPrompt = agentFacade.currentContext.value.systemPrompt) }
            }
            is SendLogsToSupport -> sendLogs()
            ClearLocalCaches -> if (!currentState.isClearingLocalCaches) {
                setState { copy(showClearLocalCachesConfirmation = true, clearLocalCachesMessage = null) }
            }
            CancelClearLocalCaches -> setState { copy(showClearLocalCachesConfirmation = false) }
            ConfirmClearLocalCaches -> clearLocalCaches()
            OpenPrivacyPolicy -> openPrivacyPolicy()
            RefreshBalance -> fetchBalance()
            GoToMain -> {
                leaveSettings(SettingsEffect.CloseScreen)
            }
            OpenTools -> leaveSettings(SettingsEffect.OpenTools)
            is SelectDefaultCalendar -> {
                keysProvider.defaultCalendar = event.name
                setState { copy(defaultCalendar = event.name) }
            }
            ConnectMicrosoft -> updateMicrosoftAccount(connect = true)
            DisconnectMicrosoft -> updateMicrosoftAccount(connect = false)
            FetchCalendars -> fetchCalendars()
            
            // Graph Logs
            OpenGraphSessions, BackToSessions -> {
                val sessions = withContext(settingsDispatcher) { sessionRepository.loadAll() }
                setState {
                    copy(currentScreen = SettingsSubScreen.SESSIONS, graphSessions = sessions, selectedSession = null)
                }
            }
            is OpenGraphVisualization -> {
                val session = withContext(settingsDispatcher) { sessionRepository.loadById(event.sessionId) }
                setState { copy(currentScreen = SettingsSubScreen.VISUALIZATION, selectedSession = session) }
            }
            BackToSettings -> setState { copy(currentScreen = SettingsSubScreen.MAIN) }
            OpenFoldersManagement -> setState { copy(currentScreen = SettingsSubScreen.FOLDERS) }
            OpenTelegramSettings -> setState { copy(currentScreen = SettingsSubScreen.TELEGRAM) }
            CreateControlBot -> createTelegramBot()
            DisconnectTelegramBot -> checkBotBeforeDisconnect()
            ConfirmDisconnectTelegramBot -> disconnectBot()
            CancelDisconnectTelegramBot -> setState { copy(showBotDeleteConfirmation = false) }
            is SelectSettingsSection -> setState { copy(activeSection = event.section) }
        }
    }

    private suspend fun handleEscapePressed() {
        val state = currentState
        val event = when (state.currentScreen) {
            SettingsSubScreen.MAIN -> when {
                state.localModelDownloadState != null || state.localModelDownloadPrompt != null -> CancelLocalModelDownload
                state.showAgentSwitchConfirmation -> CancelAgentSwitch
                else -> GoToMain
            }
            SettingsSubScreen.TELEGRAM -> if (state.showBotDeleteConfirmation) {
                CancelDisconnectTelegramBot
            } else {
                BackToSettings
            }
            SettingsSubScreen.VISUALIZATION -> BackToSessions
            SettingsSubScreen.SESSIONS, SettingsSubScreen.FOLDERS -> BackToSettings
        }
        handleEvent(event)
    }

    private suspend fun createTelegramBot() {
        runTelegramOperation(
            fallbackError = getString(Res.string.error_failed_to_create_bot),
            action = {
                createControlBot(forceNew = true)
                restartControlBotPolling()
            },
        ) {
            setState { copy(isTelegramBotActive = true) }
            send(SettingsEffect.ShowSnackbar(getString(Res.string.bot_created_success_message)))
        }
    }

    private suspend fun checkBotBeforeDisconnect() {
        runTelegramOperation(
            fallbackError = getString(Res.string.error_failed_to_delete_bot),
            action = {
                val activeUsername = fetchActiveBotUsernameFromBotFather()
                if (activeUsername == null) {
                    deleteControlBot(forceNew = true)
                    stopControlBotPolling()
                }
                activeUsername
            },
        ) { activeUsername ->
            if (activeUsername != null) {
                setState {
                    copy(
                        showBotDeleteConfirmation = true,
                        botNameToDelete = activeUsername,
                    )
                }
            } else {
                setState { copy(isTelegramBotActive = false) }
                send(SettingsEffect.ShowSnackbar(getString(Res.string.bot_deleted_success_message)))
            }
        }
    }

    private suspend fun disconnectBot() {
        runTelegramOperation(
            fallbackError = getString(Res.string.error_failed_to_delete_bot),
            action = {
                deleteControlBot(forceNew = true)
                stopControlBotPolling()
            },
        ) {
            setState { copy(isTelegramBotActive = false, showBotDeleteConfirmation = false) }
            send(SettingsEffect.ShowSnackbar(getString(Res.string.bot_deleted_success_message)))
        }
    }

    private suspend fun <T> runTelegramOperation(
        fallbackError: String,
        action: suspend TelegramSettingsHost.() -> T,
        onSuccess: suspend (T) -> Unit = {},
    ) {
        if (currentState.telegramOperationBusy || currentState.telegramAuthBusy) return
        setState {
            copy(
                telegramOperationBusy = true,
                telegramAuthError = null,
                telegramAuthInfo = null,
            )
        }
        viewModelScope.launch {
            try {
                onSuccess(withContext(settingsDispatcher) { telegramSettingsHost.action() })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                setState { copy(telegramAuthError = error.message ?: fallbackError) }
            } finally {
                setState { copy(telegramOperationBusy = false) }
            }
        }
    }

    override suspend fun handleSideEffect(effect: SettingsEffect) = when (effect) {
        SettingsEffect.CloseScreen,
        SettingsEffect.OpenTools,
        SettingsEffect.NotifyOnSystemPrompt,
        is SettingsEffect.ShowSnackbar -> l.debug("ignore effect: {}", effect)
    }

    private suspend fun applySelectedModel(model: LLMModel) {
        flushPendingSystemPromptSave()
        val previousEmbeddingsModel = keysProvider.embeddingsModel
        val newPrompt = agentFacade.setModel(model)
        val effectiveEmbeddingsModel = keysProvider.embeddingsModel
        if (previousEmbeddingsModel != effectiveEmbeddingsModel) {
            localModelUiHost.rebuildIndex(viewModelScope, ioDispatchers)
        }
        setState {
            copy(
                gigaModel = model,
                systemPrompt = newPrompt,
                embeddingsModel = effectiveEmbeddingsModel,
                availableEmbeddingsModels = keysProvider.availableEmbeddingsModels(localModels),
                localModelDownloadPrompt = null,
            )
        }
        fetchBalance()
        localModelPreloadJob = localModelUiHost.schedulePreload(
            scope = viewModelScope,
            dispatcher = ioDispatchers,
            currentJob = localModelPreloadJob,
            model = model,
        )
    }

    private suspend fun applySelectedAmbientAnalysisModel(model: LLMModel) {
        keysProvider.ambientAnalysisModel = model
        val effectiveModel = keysProvider.ambientAnalysisModel
        setState {
            copy(
                ambientAnalysisModel = effectiveModel,
                localModelDownloadPrompt = null,
            )
        }
        localModelPreloadJob = localModelUiHost.schedulePreload(
            scope = viewModelScope,
            dispatcher = ioDispatchers,
            currentJob = localModelPreloadJob,
            model = effectiveModel,
        )
    }

    private suspend fun confirmLocalModelDownload() {
        localModelDownloadJob = localModelUiHost.startDownload(
            scope = viewModelScope,
            dispatcher = ioDispatchers,
            currentJob = localModelDownloadJob,
            prompt = currentState.localModelDownloadPrompt,
            updateDownloadState = { state ->
                setState {
                    copy(
                        localModelDownloadPrompt = null,
                        localModelDownloadState = state,
                    )
                }
            },
            onSuccess = { prompt ->
                when (pendingLocalModelSelectionTarget) {
                    LocalModelSelectionTarget.AGENT -> applySelectedModel(prompt.model)
                    LocalModelSelectionTarget.AMBIENT_ANALYSIS -> applySelectedAmbientAnalysisModel(prompt.model)
                }
                pendingLocalModelSelectionTarget = LocalModelSelectionTarget.AGENT
                setState { copy(localModelDownloadState = null) }
            },
            onError = { error ->
                send(SettingsEffect.ShowSnackbar(error.message ?: getString(Res.string.local_model_download_failed)))
            }
        )?.also { job ->
            job.invokeOnCompletion {
                if (localModelDownloadJob === job) {
                    localModelDownloadJob = null
                }
            }
        }
    }

    private suspend fun cancelLocalModelDownload() {
        localModelDownloadJob = localModelUiHost.cancelDownload(
            currentJob = localModelDownloadJob,
            hasActiveDownload = currentState.localModelDownloadState != null,
            clearDownloadState = {
                setState {
                    copy(
                        localModelDownloadPrompt = null,
                        localModelDownloadState = null,
                    )
                }
            },
            onCancelled = {
                send(SettingsEffect.ShowSnackbar(getString(Res.string.local_model_download_cancelled)))
            },
        )
    }

    private suspend fun refreshFromProvider() = withContext(settingsDispatcher) {
        val voiceSpeed = settingsHostPreferences.voiceSpeed
        val mcpServersJson = pendingTextSettingDrafts[DeferredTextSetting.MCP_SERVERS_JSON] ?: (keysProvider.mcpServersJson ?: "")
        val openaiBaseUrl = pendingTextSettingDrafts[DeferredTextSetting.OPENAI_BASE_URL]
            ?: (keysProvider.openaiBaseUrl ?: "")
        val openaiModel = pendingTextSettingDrafts[DeferredTextSetting.OPENAI_MODEL]
            ?: (keysProvider.openaiModel ?: "")
        val supportEmail = pendingTextSettingDrafts[DeferredTextSetting.SUPPORT_EMAIL]
            ?: (keysProvider.supportEmail ?: DEFAULT_SUPPORT_EMAIL)
        val apiKeyAvailability = apiKeyAvailabilityUseCase.availability()
        val apiKeyFields = apiKeyAvailability.fields
            .asSequence()
            .filterNot { it == ApiKeyField.CODEX }
            .associateWith { field ->
                when (val current = currentState.apiKeyFields[field]) {
                    is ApiKeyFieldState.Editable,
                    ApiKeyFieldState.Revealing -> current
                    else -> initialApiKeyState(field)
                }
            }

        val availableLlmModels = keysProvider.availableLlmModels(localModels)
        val configuredLlmModel = keysProvider.gigaModel
        val selectedLlmModel = pickConfiguredOrDefault(
            configured = configuredLlmModel,
            available = availableLlmModels,
        ) { keysProvider.defaultChatModel(localModels) }
        val availableAmbientAnalysisModels = localModels.availableGigaModels()
        val configuredAmbientAnalysisModel = keysProvider.ambientAnalysisModel
        val selectedAmbientAnalysisModel = pickConfiguredOrDefault(
            configured = configuredAmbientAnalysisModel,
            available = availableAmbientAnalysisModels,
        ) { localModels.defaultGigaModel()?.takeIf { it in availableAmbientAnalysisModels } }
        if (selectedAmbientAnalysisModel != configuredAmbientAnalysisModel) {
            keysProvider.ambientAnalysisModel = selectedAmbientAnalysisModel
        }
        val downloadPrompt = localModelUiHost.downloadPromptFor(selectedLlmModel)
        val selectedPrompt = if (downloadPrompt == null) {
            agentFacade.setModel(selectedLlmModel)
        } else {
            agentFacade.currentContext.value.systemPrompt
        }
        val activeAgentId = agentFacade.activeAgentId.value
        val availableAgents = agentFacade.availableAgents

        val configuredEmbeddingsModel = keysProvider.embeddingsModel
        val availableEmbeddingsModels = keysProvider.availableEmbeddingsModels(localModels)
        val selectedEmbeddingsModel = pickConfiguredOrDefault(
            configured = configuredEmbeddingsModel,
            available = availableEmbeddingsModels,
        ) { keysProvider.defaultEmbeddingsModel(availableEmbeddingsModels) }
        if (selectedEmbeddingsModel != configuredEmbeddingsModel) {
            keysProvider.embeddingsModel = selectedEmbeddingsModel
            localModelUiHost.rebuildIndex(viewModelScope, ioDispatchers)
        }

        val windowsSpeech = windowsSpeechModel
        val localWindowsSpeechAvailable = windowsSpeech?.isInstalled() == true
        val availableVoiceRecognitionModels = keysProvider.availableVoiceRecognitionModels(
            localMacOsSpeechAvailable = settingsHostPreferences.isLocalMacOsSpeechAvailable(),
            localWindowsSpeechAvailable = localWindowsSpeechAvailable,
        )
        val configuredVoiceRecognitionModel = keysProvider.voiceRecognitionModel
        val selectedVoiceRecognitionModel =
            if (configuredVoiceRecognitionModel == VoiceRecognitionModel.LocalWindowsWhisper && windowsSpeech != null) {
                configuredVoiceRecognitionModel
            } else {
                pickConfiguredOrDefault(configuredVoiceRecognitionModel, availableVoiceRecognitionModels) {
                    defaultVoiceRecognitionModel(availableVoiceRecognitionModels)
                }
            }
        if (selectedVoiceRecognitionModel != configuredVoiceRecognitionModel) {
            keysProvider.voiceRecognitionModel = selectedVoiceRecognitionModel
        }

        val codexConnected = keysProvider.hasKey(LlmProvider.CODEX)
        val configuredKeysCount = configuredKeysCount(
            apiKeyFields,
            codexConnected,
            apiKeyAvailability.fields,
        )

        setState {
            copy(
                apiKeyFields = apiKeyFields,
                codexConnected = codexConnected,
                availableApiKeyFields = apiKeyAvailability.fields,
                availableApiKeyProviders = apiKeyAvailability.providers,
                supportsVoiceRecognitionApiKeys = apiKeyAvailability.supportsVoiceRecognitionApiKeys,
                configuredKeysCount = configuredKeysCount,
                openaiBaseUrl = openaiBaseUrl,
                openaiModel = openaiModel,
                mcpServersJson = mcpServersJson,
                useFewShotExamples = keysProvider.useFewShotExamples,
                useStreaming = keysProvider.useStreaming,
                notificationSoundEnabled = keysProvider.notificationSoundEnabled,
                voiceInputReviewEnabled = keysProvider.voiceInputReviewEnabled,
                useEnglishVersion = keysProvider.regionProfile == REGION_EN,
                useEnglishInterface = settingsHostPreferences.useEnglishInterface,
                themeMode = settingsHostPreferences.themeMode.value,
                safeModeEnabled = keysProvider.safeModeEnabled,
                activeAgentId = activeAgentId,
                availableAgents = availableAgents,
                gigaModel = selectedLlmModel,
                ambientAnalysisModel = selectedAmbientAnalysisModel,
                embeddingsModel = selectedEmbeddingsModel,
                voiceRecognitionModel = selectedVoiceRecognitionModel,
                localModelDownloadPrompt = downloadPrompt,
                availableLlmModels = availableLlmModels,
                availableAmbientAnalysisModels = availableAmbientAnalysisModels,
                availableEmbeddingsModels = availableEmbeddingsModels,
                availableVoiceRecognitionModels = availableVoiceRecognitionModels,
                canInstallWindowsSpeech = windowsSpeech != null && !localWindowsSpeechAvailable,
                requestTimeoutMillis = keysProvider.requestTimeoutMillis,
                requestTimeoutInput = keysProvider.requestTimeoutMillis.toString(),
                contextSize = keysProvider.contextSize,
                contextSizeInput = keysProvider.contextSize.toString(),
                temperature = keysProvider.temperature,
                temperatureInput = keysProvider.temperature.toString(),
                supportEmail = supportEmail,
                systemPrompt = pendingTextSettingDrafts[DeferredTextSetting.SYSTEM_PROMPT] ?: selectedPrompt,
                defaultCalendar = keysProvider.defaultCalendar,
                voiceSpeed = voiceSpeed,
                voiceSpeedInput = voiceSpeed.toString(),
            )
        }
    }

    private suspend fun handleDeferredKeyInput(field: ApiKeyField, value: String) {
        if (currentState.apiKeyFields[field] !is ApiKeyFieldState.Editable) return
        pendingKeyDrafts[field] = value
        setDeferredKeyState(field, value)
        pendingKeySaveJobs.remove(field)?.cancel()
        pendingKeySaveJobs[field] = viewModelScope.launch {
            delay(KEY_INPUT_SAVE_DEBOUNCE_MS)
            pendingKeySaveJobs.remove(field)
            persistDeferredKeySave(field)
        }
    }

    private suspend fun setDeferredKeyState(field: ApiKeyField, value: String) {
        setState {
            val current = apiKeyFields[field] as? ApiKeyFieldState.Editable
                ?: return@setState this
            val updatedFields = apiKeyFields + (
                field to current.copy(value = value)
            )
            copy(
                apiKeyFields = updatedFields,
                configuredKeysCount = configuredKeysCount(updatedFields, codexConnected),
            )
        }
    }

    private suspend fun persistDeferredKeySave(field: ApiKeyField) {
        val value = pendingKeyDrafts[field] ?: return
        if (!persistApiKey(field, value)) return
        if (pendingKeyDrafts[field] == value) {
            pendingKeyDrafts.remove(field)
        }
        if (field.requiresRefreshAfterSave) {
            flushPendingSystemPromptSave()
            refreshFromProvider()
        }
        if (field.requiresBalanceRefreshAfterSave) {
            fetchBalance()
        }
    }

    private suspend fun flushPendingKeySaves() {
        if (pendingKeyDrafts.isEmpty() && pendingKeySaveJobs.isEmpty()) return

        val jobs = pendingKeySaveJobs.values.toList()
        pendingKeySaveJobs.clear()
        jobs.forEach { it.cancelAndJoin() }

        val draftsToPersist = pendingKeyDrafts.toMap()
        if (draftsToPersist.isEmpty()) return

        draftsToPersist
            .filter { (field, value) -> persistApiKey(field, value) }
            .forEach { (field, value) ->
                if (pendingKeyDrafts[field] == value) {
                    pendingKeyDrafts.remove(field)
                }
            }
    }

    private suspend fun toggleApiKeyVisibility(field: ApiKeyField) {
        if (field == ApiKeyField.CODEX || field !in currentState.availableApiKeyFields) return
        when (val state = currentState.apiKeyFields[field] ?: initialApiKeyState(field)) {
            ApiKeyFieldState.StoredHidden -> revealApiKey(field)

            ApiKeyFieldState.Revealing -> Unit

            is ApiKeyFieldState.Editable -> {
                if (state.revealed) {
                    flushPendingKeySave(field)
                    updateApiKeyField(field, initialApiKeyState(field))
                } else {
                    updateApiKeyField(field, state.copy(revealed = true))
                }
            }
        }
    }

    private suspend fun revealApiKey(field: ApiKeyField) {
        updateApiKeyField(field, ApiKeyFieldState.Revealing)
        try {
            updateApiKeyField(
                field,
                ApiKeyFieldState.Editable(value = readApiKey(field), revealed = true),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            l.warn("Failed to reveal API key for {}", field, error)
            updateApiKeyField(field, ApiKeyFieldState.Editable("", revealed = true))
            send(SettingsEffect.ShowSnackbar(getString(Res.string.error_failed_reveal_api_key)))
        }
    }

    private suspend fun flushPendingKeySave(field: ApiKeyField) {
        pendingKeySaveJobs.remove(field)?.cancelAndJoin()
        persistDeferredKeySave(field)
    }

    private suspend fun persistApiKey(field: ApiKeyField, value: String): Boolean = try {
        withContext(settingsDispatcher) {
            val storedValue = value.takeUnless(String::isBlank)
            when (field) {
                ApiKeyField.GIGA_CHAT -> keysProvider.gigaChatKey = storedValue
                ApiKeyField.QWEN_CHAT -> keysProvider.qwenChatKey = storedValue
                ApiKeyField.AI_TUNNEL -> keysProvider.aiTunnelKey = storedValue
                ApiKeyField.ANTHROPIC -> keysProvider.anthropicKey = storedValue
                ApiKeyField.OPENAI -> keysProvider.openaiKey = storedValue
                ApiKeyField.POLZA -> keysProvider.polzaApiKey = storedValue
                ApiKeyField.CODEX -> error("Codex credentials are OAuth-controlled")
            }
        }
        true
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        l.warn("Failed to persist API key for {}", field, error)
        send(SettingsEffect.ShowSnackbar(getString(Res.string.error_failed_save_api_key)))
        false
    }

    private suspend fun readApiKey(field: ApiKeyField): String = withContext(settingsDispatcher) {
        when (field) {
            ApiKeyField.GIGA_CHAT -> keysProvider.gigaChatKey
            ApiKeyField.QWEN_CHAT -> keysProvider.qwenChatKey
            ApiKeyField.AI_TUNNEL -> keysProvider.aiTunnelKey
            ApiKeyField.ANTHROPIC -> keysProvider.anthropicKey
            ApiKeyField.OPENAI -> keysProvider.openaiKey
            ApiKeyField.POLZA -> keysProvider.polzaApiKey
            ApiKeyField.CODEX -> error("Codex credentials are OAuth-controlled")
        } ?: error("Configured API key could not be read")
    }

    private fun initialApiKeyState(field: ApiKeyField): ApiKeyFieldState =
        if (hasApiKey(field)) ApiKeyFieldState.StoredHidden else ApiKeyFieldState.Editable("", false)

    private fun hasApiKey(field: ApiKeyField): Boolean = when (field) {
        ApiKeyField.GIGA_CHAT -> keysProvider.hasKey(LlmProvider.GIGA)
        ApiKeyField.QWEN_CHAT -> keysProvider.hasKey(LlmProvider.QWEN)
        ApiKeyField.AI_TUNNEL -> keysProvider.hasKey(LlmProvider.AI_TUNNEL)
        ApiKeyField.ANTHROPIC -> keysProvider.hasKey(LlmProvider.ANTHROPIC)
        ApiKeyField.OPENAI -> keysProvider.hasKey(LlmProvider.OPENAI)
        ApiKeyField.POLZA -> keysProvider.hasKey(VoiceRecognitionProvider.POLZA)
        ApiKeyField.CODEX -> keysProvider.hasKey(LlmProvider.CODEX)
    }

    private suspend fun leaveSettings(effect: SettingsEffect) {
        setState { copy(apiKeyFields = apiKeyFields.mapValues { (_, state) -> state.concealed() }) }
        flushPendingKeySaves()
        flushPendingTextSettingSaves()
        send(effect)
    }

    private suspend fun updateApiKeyField(field: ApiKeyField, state: ApiKeyFieldState) {
        setState {
            val updatedFields = apiKeyFields + (field to state)
            copy(
                apiKeyFields = updatedFields,
                configuredKeysCount = configuredKeysCount(updatedFields, codexConnected),
            )
        }
    }

    private fun configuredKeysCount(
        fields: Map<ApiKeyField, ApiKeyFieldState>,
        codexConnected: Boolean,
        availableFields: Set<ApiKeyField> = currentState.availableApiKeyFields,
    ): Int = fields.values.count(ApiKeyFieldState::isConfigured) +
        if (codexConnected && ApiKeyField.CODEX in availableFields) 1 else 0

    private suspend fun handleDeferredTextSettingInput(field: DeferredTextSetting, value: String) {
        pendingTextSettingDrafts[field] = value
        setDeferredTextSettingState(field, value)
        pendingTextSettingSaveJobs.remove(field)?.cancel()
        pendingTextSettingSaveJobs[field] = viewModelScope.launch {
            delay(TEXT_INPUT_SAVE_DEBOUNCE_MS)
            pendingTextSettingSaveJobs.remove(field)
            persistDeferredTextSettingSave(field)
        }
    }

    private suspend fun setDeferredTextSettingState(field: DeferredTextSetting, value: String) {
        when (field) {
            DeferredTextSetting.MCP_SERVERS_JSON -> setState { copy(mcpServersJson = value) }
            DeferredTextSetting.OPENAI_BASE_URL -> setState { copy(openaiBaseUrl = value) }
            DeferredTextSetting.OPENAI_MODEL -> setState { copy(openaiModel = value) }
            DeferredTextSetting.SUPPORT_EMAIL -> setState {
                copy(supportEmail = value, sendLogsMessage = null, sendLogsPath = null)
            }
            DeferredTextSetting.SYSTEM_PROMPT -> setState { copy(systemPrompt = value) }
        }
    }

    private suspend fun persistDeferredTextSettingSave(field: DeferredTextSetting) {
        val value = pendingTextSettingDrafts[field] ?: return
        when (field) {
            DeferredTextSetting.MCP_SERVERS_JSON -> withContext(Dispatchers.IO) {
                keysProvider.mcpServersJson = value
            }
            DeferredTextSetting.OPENAI_BASE_URL -> withContext(Dispatchers.IO) {
                keysProvider.openaiBaseUrl = value.trim().takeUnless(String::isBlank)
            }
            DeferredTextSetting.OPENAI_MODEL -> withContext(Dispatchers.IO) {
                val wasCustomOpenAiCompatibleModelSelected = keysProvider.gigaModel == LLMModel.OpenAICompatibleCustom
                keysProvider.openaiModel = value.trim().takeUnless(String::isBlank)
                if (wasCustomOpenAiCompatibleModelSelected && keysProvider.openaiModel.isNullOrBlank()) {
                    keysProvider.gigaModel = keysProvider.defaultChatModel(localModels)
                        ?: LLMModel.OpenAIGpt5Mini
                }
            }
            DeferredTextSetting.SUPPORT_EMAIL -> withContext(Dispatchers.IO) {
                keysProvider.supportEmail = value
            }
            DeferredTextSetting.SYSTEM_PROMPT -> {
                agentFacade.updateSystemPrompt(value)
                send(SettingsEffect.NotifyOnSystemPrompt)
            }
        }
        if (pendingTextSettingDrafts[field] == value) {
            pendingTextSettingDrafts.remove(field)
        }
        if (field == DeferredTextSetting.OPENAI_MODEL) {
            refreshFromProvider()
        }
    }

    private suspend fun flushPendingTextSettingSaves() {
        if (pendingTextSettingDrafts.isEmpty() && pendingTextSettingSaveJobs.isEmpty()) return

        val jobs = pendingTextSettingSaveJobs.values.toList()
        pendingTextSettingSaveJobs.clear()
        jobs.forEach { it.cancelAndJoin() }

        val fieldsToPersist = pendingTextSettingDrafts.keys.toList()
        fieldsToPersist.forEach { field ->
            runCatching { persistDeferredTextSettingSave(field) }.onFailure { error ->
                if (error is CancellationException) throw error
                l.warn("Failed to save $field", error)
            }
        }
    }

    private suspend fun flushPendingSystemPromptSave() {
        if (DeferredTextSetting.SYSTEM_PROMPT !in pendingTextSettingDrafts &&
            DeferredTextSetting.SYSTEM_PROMPT !in pendingTextSettingSaveJobs
        ) return

        pendingTextSettingSaveJobs.remove(DeferredTextSetting.SYSTEM_PROMPT)?.cancelAndJoin()
        persistDeferredTextSettingSave(DeferredTextSetting.SYSTEM_PROMPT)
    }

    private suspend fun cancelPendingSystemPromptSave() {
        pendingTextSettingSaveJobs.remove(DeferredTextSetting.SYSTEM_PROMPT)?.cancelAndJoin()
        pendingTextSettingDrafts.remove(DeferredTextSetting.SYSTEM_PROMPT)
    }

    private fun <T> pickConfiguredOrDefault(
        configured: T,
        available: List<T>,
        default: () -> T?,
    ): T = when {
        available.isEmpty() -> configured
        configured in available -> configured
        else -> default() ?: available.first()
    }

    private fun installWindowsSpeech() {
        val model = windowsSpeechModel ?: return
        if (windowsSpeechInstall?.isActive == true) return
        windowsSpeechInstall = viewModelScope.launch(settingsDispatcher) {
            setState { copy(isInstallingWindowsSpeech = true) }
            try {
                val previous = keysProvider.voiceRecognitionModel
                model.install()
                if (keysProvider.voiceRecognitionModel == previous) {
                    keysProvider.voiceRecognitionModel = VoiceRecognitionModel.LocalWindowsWhisper
                }
                refreshFromProvider()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                l.warn("Offline speech model download failed", error)
                send(SettingsEffect.ShowSnackbar(getString(Res.string.windows_speech_download_failed)))
            } finally {
                setState { copy(isInstallingWindowsSpeech = false) }
            }
        }
    }

    private fun updateMicrosoftAccount(connect: Boolean) {
        val host = microsoftAccountHost ?: return
        if (microsoftAccountJob?.isActive == true) {
            if (!connect) microsoftAccountJob?.cancel()
            return
        }
        microsoftAccountJob = viewModelScope.launch(settingsDispatcher) {
            setState { copy(microsoftAccountBusy = true, microsoftAccountError = null) }
            try {
                if (connect) host.connect() else host.disconnect()
                val status = host.status()
                setState { copy(microsoftAccount = status, availableCalendars = emptyList()) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                setState { copy(microsoftAccountError = error.message ?: "Microsoft sign-in failed.") }
            } finally {
                setState { copy(microsoftAccountBusy = false) }
            }
        }
    }

    private fun fetchCalendars() = viewModelScope.launch(Dispatchers.IO) {
        if (currentState.isLoadingCalendars) return@launch
        setState { copy(isLoadingCalendars = true) }

        try {
            val result = calendarListProvider()
            val calendars = result.asSequence().map(String::trim).filter(String::isNotBlank).distinct().sorted().toList()
            setState { copy(availableCalendars = calendars) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            l.error("Error fetching calendars", error)
            val status = microsoftAccountHost?.status()
            setState {
                copy(
                    availableCalendars = emptyList(),
                    microsoftAccount = status,
                    microsoftAccountError = if (status == null) null else error.message,
                )
            }
        } finally {
            setState { copy(isLoadingCalendars = false) }
        }
    }

    private fun clearLocalCaches() {
        if (!currentState.showClearLocalCachesConfirmation || currentState.isClearingLocalCaches) return
        setState { copy(showClearLocalCachesConfirmation = false, isClearingLocalCaches = true) }
        viewModelScope.launch {
            try {
                localCacheCleaner.clear()
                val message = getString(Res.string.local_caches_cleared)
                setState { copy(clearLocalCachesMessage = message, sendLogsMessage = null, sendLogsPath = null) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                l.warn("Failed to clear local caches", error)
                val message = getString(Res.string.error_clear_local_caches)
                setState { copy(clearLocalCachesMessage = message) }
            } finally {
                setState { copy(isClearingLocalCaches = false) }
            }
        }
    }

    private fun sendLogs() = viewModelScope.launch(Dispatchers.IO) {
        val email = currentState.supportEmail.ifBlank { DEFAULT_SUPPORT_EMAIL }
        val resolvedLogDir = supportLogService.logDirectoryPath()
        setState {
            copy(
                isSendingLogs = true,
                sendLogsMessage = null,
                supportEmail = email,
                sendLogsPath = resolvedLogDir
            )
        }

        val result = runCatching { supportLogService.sendLatestLogs(email) }
        result
            .onSuccess { sendResult ->
                setState {
                    copy(
                        isSendingLogs = false,
                        sendLogsMessage = sendResult.message,
                        supportEmail = sendResult.recipient,
                        sendLogsPath = sendResult.logArchivePath,
                    )
                }
            }
            .onFailure { error ->
                val errorMsg = error.message ?: getString(Res.string.error_failed_send_logs)
                setState {
                    copy(
                        isSendingLogs = false,
                        sendLogsMessage = errorMsg,
                        sendLogsPath = resolvedLogDir,
                    )
                }
            }
    }

    private fun openPrivacyPolicy() = viewModelScope.launch(Dispatchers.IO) {
        privacyPolicyOpener.openPrivacyPolicy(keysProvider.regionProfile).onFailure { error ->
            l.warn("Failed to open privacy policy", error)
            val fallbackMessage = getString(Res.string.error_failed_open_privacy_policy)
            send(SettingsEffect.ShowSnackbar(error.message ?: fallbackMessage))
        }
    }

    private fun fetchBalance() = viewModelScope.launch(Dispatchers.IO) {
        if (currentState.isBalanceLoading) return@launch

        when (currentState.gigaModel.provider) {
            LlmProvider.GIGA -> {
                if (!keysProvider.hasKey(LlmProvider.GIGA)) {
                    val errorMsg = getString(Res.string.error_gigachat_key_missing)
                    setState {
                        copy(
                            balance = emptyList(),
                            balanceError = errorMsg,
                            isBalanceLoading = false
                        )
                    }
                    return@launch
                }
            }
            LlmProvider.QWEN -> {
                val errorMsg = getString(Res.string.error_balance_unavailable_qwen)
                setState {
                    copy(
                        balance = emptyList(),
                        balanceError = errorMsg,
                        isBalanceLoading = false
                    )
                }
                return@launch
            }
            LlmProvider.AI_TUNNEL -> {
                val errorMsg = getString(Res.string.error_balance_unavailable_aitunnel)
                setState {
                    copy(
                        balance = emptyList(),
                        balanceError = errorMsg,
                        isBalanceLoading = false
                    )
                }
                return@launch
            }
            LlmProvider.ANTHROPIC -> {
                val errorMsg = getString(Res.string.error_balance_unavailable_anthropic)
                setState {
                    copy(
                        balance = emptyList(),
                        balanceError = errorMsg,
                        isBalanceLoading = false
                    )
                }
                return@launch
            }
            LlmProvider.OPENAI -> {
                val errorMsg = getString(Res.string.error_balance_unavailable_openai)
                setState {
                    copy(
                        balance = emptyList(),
                        balanceError = errorMsg,
                        isBalanceLoading = false
                    )
                }
                return@launch
            }
            LlmProvider.LOCAL -> {
                setState {
                    copy(
                        balance = emptyList(),
                        balanceError = "Balance is not available for the local provider.",
                        isBalanceLoading = false
                    )
                }
                return@launch
            }
            LlmProvider.CODEX -> {
                setState {
                    copy(
                        balance = emptyList(),
                        balanceError = "Balance is not available for Codex.",
                        isBalanceLoading = false
                    )
                }
                return@launch
            }

        }

        setState { copy(isBalanceLoading = true, balanceError = null) }

        when (val result = chatApi.balance()) {
            is LLMResponse.Balance.Ok -> setState {
                copy(
                    balance = result.balance,
                    isBalanceLoading = false,
                    balanceError = null,
                )
            }

            is LLMResponse.Balance.Error -> setState {
                copy(
                    balance = emptyList(),
                    isBalanceLoading = false,
                    balanceError = result.message,
                )
            }
        }
    }

    private suspend fun submitTelegramPhone() {
        val phone = currentState.telegramPhoneInput.trim()
        if (phone.isBlank()) {
            setTelegramAuthError(getString(Res.string.error_enter_phone))
            return
        }

        runTelegramOperation(
            action = { submitPhoneNumber(phone) },
            fallbackError = getString(Res.string.error_failed_request_code),
        )
    }

    private suspend fun submitTelegramCode() {
        val code = currentState.telegramCodeInput.trim()
        if (code.isBlank()) {
            setTelegramAuthError(getString(Res.string.error_enter_code))
            return
        }

        runTelegramOperation(
            action = { submitLoginCode(code) },
            fallbackError = getString(Res.string.error_failed_verify_code),
        )
    }

    private suspend fun submitTelegramPassword() {
        val password = currentState.telegramPasswordInput
        if (password.isBlank()) {
            setTelegramAuthError(getString(Res.string.error_enter_password))
            return
        }

        runTelegramOperation(
            action = { submitTwoFaPassword(password) },
            fallbackError = getString(Res.string.error_failed_verify_password),
        )
    }

    private suspend fun requestTelegramCodeAgain() {
        val phone = currentState.telegramPhoneInput.trim()
        if (phone.isBlank()) {
            setTelegramAuthError(getString(Res.string.error_enter_phone))
            return
        }

        runTelegramOperation(
            action = { requestCodeAgain(phone) },
            fallbackError = getString(Res.string.error_failed_request_code),
            onSuccess = {
                val message = getString(Res.string.telegram_info_code_requested_again)
                setState {
                    copy(
                        telegramCodeInput = "",
                        telegramPasswordInput = "",
                        telegramAuthInfo = message,
                    )
                }
            },
        )
    }

    private suspend fun restartTelegramAuth() = runTelegramOperation(
        action = { cancelAuth() },
        fallbackError = getString(Res.string.error_failed_request_code),
        onSuccess = {
            setState {
                copy(
                    telegramCodeInput = "",
                    telegramPasswordInput = "",
                    telegramAuthInfo = null,
                )
            }
        },
    )

    private suspend fun telegramLogout() = runTelegramOperation(
        action = { logout() },
        fallbackError = getString(Res.string.error_failed_logout),
    )

    private suspend fun setTelegramAuthError(message: String) {
        setState { copy(telegramAuthError = message, telegramAuthInfo = null) }
    }

    override fun onCleared() {
        super.onCleared()
        localModelPreloadJob?.cancel()
    }

    private enum class DeferredTextSetting {
        MCP_SERVERS_JSON,
        OPENAI_BASE_URL,
        OPENAI_MODEL,
        SUPPORT_EMAIL,
        SYSTEM_PROMPT,
    }

    private enum class LocalModelSelectionTarget {
        AGENT,
        AMBIENT_ANALYSIS,
    }

    companion object {
        private const val KEY_INPUT_SAVE_DEBOUNCE_MS = 400L
        private const val TEXT_INPUT_SAVE_DEBOUNCE_MS = 400L
    }
}

private fun CodexOAuthState.toUiState(): CodexOAuthUiState = when (this) {
    is CodexOAuthState.Idle -> CodexOAuthUiState.Idle
    is CodexOAuthState.AwaitingUserCode -> CodexOAuthUiState.AwaitingUserCode(userCode)
    is CodexOAuthState.Polling -> CodexOAuthUiState.Polling
    is CodexOAuthState.Success -> CodexOAuthUiState.Done
    is CodexOAuthState.Error -> CodexOAuthUiState.Error(message)
}

private fun ApiKeyFieldState.isConfigured(): Boolean = when (this) {
    ApiKeyFieldState.StoredHidden,
    ApiKeyFieldState.Revealing -> true
    is ApiKeyFieldState.Editable -> value.isNotBlank()
}

private fun ApiKeyFieldState.concealed(): ApiKeyFieldState = when (this) {
    ApiKeyFieldState.StoredHidden -> this
    ApiKeyFieldState.Revealing -> ApiKeyFieldState.StoredHidden
    is ApiKeyFieldState.Editable -> if (value.isBlank()) {
        copy(revealed = false)
    } else {
        ApiKeyFieldState.StoredHidden
    }
}

private val ApiKeyField.requiresRefreshAfterSave: Boolean
    get() = this != ApiKeyField.CODEX

private val ApiKeyField.requiresBalanceRefreshAfterSave: Boolean
    get() = this == ApiKeyField.GIGA_CHAT || this == ApiKeyField.QWEN_CHAT
