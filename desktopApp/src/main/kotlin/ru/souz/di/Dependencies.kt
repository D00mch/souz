package ru.souz.di

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.plus
import org.kodein.di.DI
import org.kodein.di.bindSingleton
import org.kodein.di.instance
import org.kodein.di.instanceOrNull
import ru.souz.ambient.AmbientBlockAnalyzer
import ru.souz.ambient.AmbientLocalLlm
import ru.souz.ambient.AmbientTranscriptionService
import ru.souz.ambient.DefaultAmbientTranscriptionService
import ru.souz.ambient.LocalChatAmbientLocalLlm
import ru.souz.ambient.LocalLlmAmbientBlockAnalyzer
import ru.souz.ambient.PcmAudioFrameSource
import ru.souz.ambient.selectAmbientLocalModel
import ru.souz.paths.SouzPaths
import ru.souz.agent.agentDiModule
import ru.souz.agent.AgentFacade
import ru.souz.agent.knowledge.ConversationKnowledgeStore
import ru.souz.knowledge.SandboxConversationKnowledgeStore
import ru.souz.agent.spi.AgentDesktopInfoRepository
import ru.souz.agent.spi.AgentTelemetry
import ru.souz.agent.spi.AgentToolCatalog
import ru.souz.agent.spi.AgentToolsFilter
import ru.souz.agent.spi.McpToolProvider
import ru.souz.service.audio.ActiveSoundRecorderImpl
import ru.souz.service.audio.ActiveRecorderPcmAudioFrameSource
import ru.souz.service.audio.ActiveSoundRecorder
import ru.souz.service.audio.InMemoryAudioRecorder
import ru.souz.service.audio.Say
import ru.souz.db.ConfigStore
import ru.souz.db.DesktopDataExtractor
import ru.souz.db.DesktopInfoRepository
import ru.souz.db.SettingsProvider
import ru.souz.db.VectorDB
import ru.souz.db.SqliteGraphSessionRepository
import ru.souz.agent.session.GraphSessionRepository
import ru.souz.llms.polza.PolzaVoiceAPI
import ru.souz.llms.http.GigaHttpClientResource
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.giga.toGiga
import ru.souz.llms.LocalModelAvailability
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.LlmProvider
import ru.souz.llms.local.LocalChatAPI
import ru.souz.llms.local.LocalModelProfiles
import ru.souz.llms.local.LocalModelStore
import ru.souz.llms.local.LocalProviderAvailability
import ru.souz.service.keys.Keys
import ru.souz.service.keys.prepareWindowsCtrlShortcut
import ru.souz.llms.tunnel.AiTunnelVoiceAPI
import ru.souz.llms.openai.OpenAIVoiceAPI
import ru.souz.llms.runtime.ApiClassifier
import ru.souz.llms.runtime.JevClassifier
import ru.souz.tool.UserMessageClassifier
import ru.souz.runtime.sandbox.DefaultRuntimeSandboxFactory
import ru.souz.runtime.sandbox.RuntimeSandboxFactory
import ru.souz.runtime.sandbox.RuntimeSandbox
import ru.souz.runtime.sandbox.SandboxCommandExecutor
import ru.souz.runtime.sandbox.SandboxFileSystem
import ru.souz.runtime.sandbox.SandboxScope
import ru.souz.runtime.sandbox.ToolInvocationRuntimeSandboxResolver
import ru.souz.service.mcp.McpClientManager
import ru.souz.service.mcp.McpConfigProvider
import ru.souz.service.maintenance.DesktopStateCleanup
import ru.souz.service.maintenance.DesktopLocalCacheCleaner
import ru.souz.ui.host.LocalCacheCleaner
import ru.souz.ui.settings.SupportLogSender
import ru.souz.service.observability.DesktopStructuredLogger
import ru.souz.service.observability.StructuredLoggingAgentTelemetry
import ru.souz.service.permissions.MacAppEnvironment
import ru.souz.service.permissions.DesktopPermissionService
import ru.souz.service.telegram.TelegramService
import ru.souz.service.telegram.TelegramBotController
import ru.souz.tool.*
import ru.souz.tool.application.*
import ru.souz.tool.browser.*
import ru.souz.tool.calendar.*
import ru.souz.tool.config.*
import ru.souz.tool.dataAnalytics.*
import ru.souz.tool.dataAnalytics.excel.ExcelReport
import ru.souz.tool.dataAnalytics.excel.ExcelRead
import ru.souz.tool.desktop.*
import ru.souz.tool.files.*
import ru.souz.tool.mail.*
import ru.souz.tool.notes.*
import ru.souz.tool.textReplace.*
import java.awt.event.KeyEvent
import java.nio.file.Path
import ru.souz.tool.math.ToolCalculator
import ru.souz.ui.main.usecases.MemoryConversationCleanup
import ru.souz.ui.main.usecases.MemoryServiceConversationCleanup
import ru.souz.service.speech.AiTunnelSpeechRecognitionProvider
import ru.souz.service.speech.LiveSpeechTranscriptionProvider
import ru.souz.service.speech.MacOsSpeechAnalyzerLiveTranscriptionProvider
import ru.souz.service.speech.MacOsSpeechBridge
import ru.souz.service.speech.MacOsSpeechRecognitionProvider
import ru.souz.service.speech.ModelAwareSpeechRecognitionProvider
import ru.souz.service.speech.OpenAISpeechRecognitionProvider
import ru.souz.service.speech.PolzaSpeechRecognitionProvider
import ru.souz.service.speech.SpeechRecognitionLanguage
import ru.souz.service.speech.SpeechRecognitionLanguageProvider
import ru.souz.service.speech.WindowsWhisperSpeechProvider
import ru.souz.service.speech.SpeechRecognitionProvider
import ru.souz.service.telegram.TelegramChatSelectionBroker
import ru.souz.service.telegram.TelegramContactSelectionBroker
import ru.souz.tool.telegram.ToolTelegramForward
import ru.souz.tool.telegram.ToolTelegramGetHistory
import ru.souz.tool.telegram.ToolTelegramReadInbox
import ru.souz.tool.telegram.ToolTelegramSavedMessages
import ru.souz.tool.telegram.ToolTelegramSearch
import ru.souz.tool.telegram.ToolTelegramSend
import ru.souz.tool.telegram.ToolTelegramSetState
import ru.souz.tool.web.ToolWebImageSearch
import ru.souz.tool.web.ToolWebPageText
import ru.souz.tool.web.internal.WebImageDownloader
import ru.souz.tool.web.internal.WebResearchClient
import ru.souz.runtime.di.FRIDA_FALLBACK_TAG
import ru.souz.runtime.di.runtimeCoreDiModule
import ru.souz.runtime.di.runtimeLlmDiModule
import ru.souz.runtime.files.FilesToolUtil
import ru.souz.skills.registry.fileSystemSkillRegistryDiModule
import ru.souz.memory.ConversationMemoryRuntime
import ru.souz.memory.DesktopConversationMemoryRuntime
import ru.souz.memory.DesktopMemoryMaintenanceBackgroundRunner
import ru.souz.memory.DesktopMemoryContextProvider
import ru.souz.memory.DesktopMemoryMaintenanceController
import ru.souz.memory.DesktopMemoryOwnerProvider
import ru.souz.memory.EmbeddingClient
import ru.souz.memory.LlmEmbeddingClient
import ru.souz.memory.LlmMemoryConsolidator
import ru.souz.memory.LlmMemoryWriter
import ru.souz.memory.MemoryCaptureService
import ru.souz.memory.MemoryConsolidator
import ru.souz.memory.MemoryMaintenanceController
import ru.souz.memory.MemoryMaintenanceWorker
import ru.souz.memory.MemoryOwnerProvider
import ru.souz.memory.MemoryRepository
import ru.souz.memory.MemoryService
import ru.souz.memory.MemoryWriter
import ru.souz.memory.SqliteMemoryRepository
import ru.souz.ui.host.CalendarListProvider
import ru.souz.ui.host.BackgroundIndexRefresher
import ru.souz.ui.host.PermissionPromptService
import ru.souz.ui.host.SettingsHostPreferences
import ru.souz.ui.host.WindowsSpeechModelHost
import ru.souz.ui.host.TelegramControlBot
import ru.souz.ui.host.TelegramUiService
import ru.souz.ui.host.UiAudioRecorder
import ru.souz.ui.host.UiSpeechPlayer

import java.net.http.HttpClient
import java.time.Duration
import ru.souz.service.microsoft.MicrosoftAccount
import ru.souz.service.microsoft.MicrosoftGraph
import ru.souz.service.microsoft.OutlookCalendar
import ru.souz.service.microsoft.OutlookMail
import ru.souz.service.microsoft.StickyNotes
import java.net.URI
import ru.souz.ui.host.MicrosoftAccountHost

private object DiTags {
    const val MODULE_MAIN = "main"

    const val TAG_LOG = "log"
    const val TAG_API = "api"
    const val TAG_LOCAL = "local"
    const val TAG_DESKTOP_TOOL_CATALOG = "desktopToolCatalog"
}

private val windowsDesktop = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

val mainDiModule = DI.Module(DiTags.MODULE_MAIN) {
    import(runtimeCoreDiModule())
    import(runtimeLlmDiModule(logObjectMapperTag = DiTags.TAG_LOG))
    import(sharedUiDiModule(), allowOverride = true)

    // utils
    bindSingleton(tag = DiTags.TAG_LOG) {
        jacksonObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .enable(SerializationFeature.INDENT_OUTPUT)
    }
    bindSingleton { Say() }
    bindSingleton<UiSpeechPlayer>(overrides = true) { instance<Say>() }
    bindSingleton<ActiveSoundRecorder> { ActiveSoundRecorderImpl() }
    bindSingleton { InMemoryAudioRecorder(instance()) }
    bindSingleton<UiAudioRecorder>(overrides = true) { instance<InMemoryAudioRecorder>() }
    bindSingleton<PcmAudioFrameSource> { ActiveRecorderPcmAudioFrameSource(instance()) }
    bindSingleton<PermissionPromptService>(overrides = true) { DesktopPermissionService() }

    // DB
    bindSingleton<CoroutineScope> {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
    bindSingleton { DesktopStateCleanup(instance<SouzPaths>().stateRoot, instance(), sessions = instance()) }
    bindSingleton<LocalCacheCleaner>(overrides = true) {
        DesktopLocalCacheCleaner(instance(), SupportLogSender(paths = instance()).logDirectory(), instance())
    }
    bindSingleton { Keys() }

    // DB
    bindSingleton { SqliteGraphSessionRepository(instance<SouzPaths>().stateRoot.resolve("desktop.db")) }
    bindSingleton<GraphSessionRepository> { instance<SqliteGraphSessionRepository>() }
    bindSingleton { VectorDB(instance<SouzPaths>().stateRoot.resolve("desktop.db")) }
    bindSingleton<LocalModelAvailability> { instance<LocalProviderAvailability>() }
    bindSingleton { DesktopInfoRepository(instance(), instance(), instance(), instance()) }
    bindSingleton<MemoryOwnerProvider> { DesktopMemoryOwnerProvider() }
    bindSingleton<MemoryRepository> {
        SqliteMemoryRepository(
            dbPath = instance<SouzPaths>().stateRoot.resolve("memory.db"),
            legacyOwnerMigrationTarget = instance<MemoryOwnerProvider>().currentOwnerId(),
        )
    }
    bindSingleton<EmbeddingClient> { LlmEmbeddingClient(instance(), instance()) }
    bindSingleton<MemoryWriter> { LlmMemoryWriter(instance(), instance()) }
    bindSingleton<MemoryConsolidator> {
        val availability = instance<LocalProviderAvailability>()
        val modelStore = instance<LocalModelStore>()
        LlmMemoryConsolidator(instance<LocalChatAPI>(), instance()) {
            LocalModelProfiles.all
                .lastOrNull { profile -> profile.gigaModel in availability.availableGigaModels() && modelStore.isPresent(profile) }
                ?.gigaModel
                ?.alias
                ?: availability.defaultGigaModel()?.alias
                ?: LocalModelProfiles.QWEN3_4B_INSTRUCT_2507.gigaModel.alias
        }
    }
    bindSingleton { MemoryService(instance(), instance()) }
    bindSingleton { MemoryCaptureService(instance(), instance()) }
    bindSingleton<MemoryConversationCleanup>(overrides = true) {
        MemoryServiceConversationCleanup(
            memoryService = instance(),
            ownerProvider = instance(),
        )
    }
    bindSingleton<MemoryMaintenanceController> {
        val dbPath = instance<SouzPaths>().stateRoot.resolve("memory.db")
        val availability = instance<LocalProviderAvailability>()
        val modelStore = instance<LocalModelStore>()
        DesktopMemoryMaintenanceController(
            dbPath = dbPath,
            worker = MemoryMaintenanceWorker(
                dbPath = dbPath,
                consolidator = instance(),
                embeddingModel = instance<EmbeddingClient>().model,
            ),
            availableModels = {
                val available = availability.availableGigaModels().toSet()
                LocalModelProfiles.all
                    .filter { profile -> profile.gigaModel in available && modelStore.isPresent(profile) }
                    .map { it.gigaModel }
            },
        )
    }
    bindSingleton {
        val agentFacade = instance<AgentFacade>()
        DesktopMemoryMaintenanceBackgroundRunner(
            controller = instance(),
            scope = instance(),
            isAppBusy = { agentFacade.isExecuting.value },
        )
    }
    bindSingleton<ConversationMemoryRuntime> {
        DesktopConversationMemoryRuntime(
            memoryService = instance(),
            captureService = instance(),
            contextProvider = DesktopMemoryContextProvider(ownerProvider = instance()),
        )
    }
    bindSingleton<AgentDesktopInfoRepository> { instance<DesktopInfoRepository>() }
    bindSingleton<BackgroundIndexRefresher>(overrides = true) { instance<DesktopInfoRepository>() }
    bindSingleton<ToolAvailabilityPolicy> { DesktopToolAvailabilityPolicy(instance()) }
    bindSingleton { ToolsSettings(instance(), instance(), instance()) }
    bindSingleton<AgentToolsFilter> { instance<ToolsSettings>() }
    bindSingleton<RuntimeSandboxFactory> { DefaultRuntimeSandboxFactory(settingsProvider = instance()) }
    bindSingleton<RuntimeSandbox> { instance<RuntimeSandboxFactory>().create(SandboxScope.localDefault()) }
    bindSingleton<ToolInvocationRuntimeSandboxResolver> {
        ToolInvocationRuntimeSandboxResolver.fixed(instance())
    }
    bindSingleton<SandboxFileSystem> { instance<RuntimeSandbox>().fileSystem }
    bindSingleton<SandboxCommandExecutor> { instance<RuntimeSandbox>().commandExecutor }
    bindSingleton { FilesToolUtil(instance<ToolInvocationRuntimeSandboxResolver>()) }
    bindSingleton<ToolPermissionBroker> { ImmediateToolPermissionBroker(instance()) }
    bindSingleton { DeferredToolModifyPermissionBroker(instance(), instance()) }
    bindSingleton { TelegramContactSelectionBroker() }
    bindSingleton { TelegramChatSelectionBroker() }
    bindSingleton { TelegramService(scope = instance<CoroutineScope>() + Dispatchers.IO) }
    bindSingleton<TelegramUiService> { instance<TelegramService>() }

    // Tools
    bindSingleton { ToolRunBashCommand }
    bindSingleton { ToolGetClipboard() }
    bindSingleton { ToolListFiles(instance()) }
    bindSingleton { ToolFindInFiles(instance()) }
    bindSingleton { ToolNewFile(instance()) }
    bindSingleton { ToolDeleteFile(instance(), instance()) }
    bindSingleton { ToolModifyFile(instance(), instance()) }
    bindSingleton { ToolMoveFile(instance(), instance()) }
    bindSingleton { ToolExtractText(instance()) }
    bindSingleton { ToolFindFilesByName(instance()) }
    bindSingleton { ToolReadPdfPages(instance()) }
    if (windowsDesktop) {
        bindSingleton { WindowsApplications() }
        bindSingleton(tag = "microsoftHttp") {
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        }
        bindSingleton {
            MicrosoftAccount(
                System.getenv("SOUZ_MICROSOFT_CLIENT_ID").orEmpty(),
                instance<SouzPaths>().stateRoot,
                instance(tag = "microsoftHttp"),
                instance<WindowsApplications>()::openUrl,
            )
        }
        bindSingleton<MicrosoftAccountHost> { instance<MicrosoftAccount>() }
        bindSingleton { MicrosoftGraph(instance(tag = "microsoftHttp"), instance<MicrosoftAccount>()::accessToken) }
        bindSingleton { OutlookMail(instance(), instance()) }
        bindSingleton {
            val settings = instance<SettingsProvider>()
            OutlookCalendar(instance(), instance(), { settings.defaultCalendar })
        }
        bindSingleton<CalendarListProvider>(overrides = true) { instance<OutlookCalendar>()::names }
        bindSingleton {
            val apps = instance<WindowsApplications>()
            StickyNotes(instance(), instance()) {
                if (!apps.launchInstalled("Microsoft.MicrosoftStickyNotes_8wekyb3d8bbwe!App")) {
                    apps.openUrl(URI.create("https://www.onenote.com/stickynotes"))
                }
            }
        }
    }
    bindSingleton { ToolOpen(instance(), instance(), if (windowsDesktop) instance<WindowsApplications>() else null) }
    if (windowsDesktop) {
        bindSingleton { WindowsChromiumProfiles(System.getenv("LOCALAPPDATA")?.let { Path.of(it) }) }
        bindSingleton(tag = BrowserType.CHROME) { ToolWindowsBrowserInfo(BrowserType.CHROME, instance()) }
        bindSingleton(tag = BrowserType.EDGE) { ToolWindowsBrowserInfo(BrowserType.EDGE, instance()) }
    }
    bindSingleton {
        val apps = if (windowsDesktop) instance<WindowsApplications>() else null
        ToolCreateNewBrowserTab(instance(), openWindowsUrl = apps?.let { it::openUrl })
    }
    bindSingleton { ToolSafariInfo(instance()) }
    bindSingleton {
        val press = if (windowsDesktop) ::pressWindowsBrowserHotkey else instance<Keys>()::press
        ToolBrowserHotkeys(press)
    }
    bindSingleton { ToolFocusOnTab(instance()) }
    bindSingleton { ToolChromeInfo(instance()) }
    bindSingleton {
        val apps = if (windowsDesktop) instance<WindowsApplications>() else null
        ToolOpenDefaultBrowser(instance(), instance(), openOnWindows = apps?.let { { openWindowsDefaultBrowser(it) } })
    }
    bindSingleton { ToolSoundConfig(ConfigStore) }
    bindSingleton { ToolSoundConfigDiff(ConfigStore) }
    bindSingleton { ToolInstructionStore(ConfigStore, instance()) }
    bindSingleton { ToolOpenNote(instance()) }
    bindSingleton { ToolCreateNote(instance(), instance()) }
    bindSingleton { ToolDeleteNote(instance(), instance()) }
    bindSingleton { ToolListNotes(instance()) }
    bindSingleton { ToolSearchNotes(instance()) }
    bindSingleton { ToolShowApps(instance(), instance(), if (windowsDesktop) instance<WindowsApplications>() else null) }
    bindSingleton { ToolCreatePlotFromCsv(instance()) }
    bindSingleton { ToolCalendarCreateEvent(instance()) }
    bindSingleton { ToolCalendarDeleteEvent(instance()) }
    bindSingleton { ToolCalendarListCalendars(instance()) }
    if (MacAppEnvironment.isMac) {
        bindSingleton<CalendarListProvider>(overrides = true) {
            {
                ToolRunBashCommand.sh(CalendarAppleScriptCommands.listCalendarsCommand(""))
                    .lines()
                    .asSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("- ") }
                    .map { it.removePrefix("- ").trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .sorted()
                    .toList()
            }
        }
    }
    bindSingleton { ToolCalendarListEvents() }
    bindSingleton { ToolMailUnreadMessagesCount(instance()) }
    bindSingleton { ToolMailListMessages(instance()) }
    bindSingleton { ToolMailReadMessage(instance()) }
    bindSingleton { MailSendApproval(instance()) }
    bindSingleton { ToolMailReplyMessage(instance(), instance()) }
    bindSingleton { ToolMailSendNewMessage(instance(), instance()) }
    bindSingleton { ToolMailSearch(instance()) }
    if (MacAppEnvironment.isMac || windowsDesktop) {
        bindSingleton {
            ToolTextReplace(
                instance(),
                prepareWindowsPaste = if (windowsDesktop) ({ prepareWindowsCtrlShortcut(KeyEvent.VK_V) }) else null,
            )
        }
        bindSingleton {
            ToolTextUnderSelection(
                instance(),
                instance(),
                prepareWindowsCopy = if (windowsDesktop) ({ prepareWindowsCtrlShortcut(KeyEvent.VK_C) }) else null,
            )
        }
    }
    bindSingleton { ToolFindFolders(instance()) }
    bindSingleton { ToolUploadFile(instance()) }
    bindSingleton { ToolDownloadFile(instance()) }
    if (MacAppEnvironment.isMac || windowsDesktop) {
        bindSingleton {
            ToolTakeScreenshot(instance(), captureOnWindows = if (windowsDesktop) ::captureWindowsDesktop else null)
        }
    }
    if (MacAppEnvironment.isMac) bindSingleton { ToolStartScreenRecording(instance()) }
    bindSingleton { ToolCalculator() }
    bindSingleton { ExcelRead(instance()) }
    bindSingleton { ExcelReport(instance()) }
    bindSingleton { WebResearchClient() }
    bindSingleton { WebImageDownloader(instance()) }
    bindSingleton { ToolWebImageSearch(filesToolUtil = instance(), webResearchClient = instance(), webImageDownloader = instance()) }
    bindSingleton { ToolWebPageText(webResearchClient = instance()) }
    bindSingleton { ToolTelegramReadInbox(instance()) }
    bindSingleton { ToolTelegramGetHistory(instance(), instance()) }
    bindSingleton { ToolTelegramSetState(instance(), instance(), instance()) }
    bindSingleton { ToolTelegramSend(instance(), instance(), instance()) }
    bindSingleton { ToolTelegramForward(instance(), instance(), instance()) }
    bindSingleton { ToolTelegramSearch(instance()) }
    bindSingleton { ToolTelegramSavedMessages(instance()) }

    bindSingleton {
        val profiles = if (windowsDesktop) instance<WindowsChromiumProfiles>() else null
        DesktopDataExtractor(
            instance(),
            instance(),
            windowsHistory = profiles?.let { { count -> it.history(detectWindowsDefaultBrowser(), count) } },
        )
    }
    bindSingleton { DesktopStructuredLogger() }
    bindSingleton<AgentTelemetry> { StructuredLoggingAgentTelemetry() }

    // API
    bindSingleton {
        PolzaVoiceAPI(instance(), instance<ProviderHttpClients>().standard)
    }
    bindSingleton<SpeechRecognitionLanguageProvider> {
        val settingsHostPreferences = instance<SettingsHostPreferences>()
        SpeechRecognitionLanguageProvider {
            if (settingsHostPreferences.useEnglishInterface) {
                SpeechRecognitionLanguage.EN
            } else {
                SpeechRecognitionLanguage.RU
            }
        }
    }
    bindSingleton {
        OpenAIVoiceAPI(instance(), instance<ProviderHttpClients>().openAi, instance())
    }
    bindSingleton {
        AiTunnelVoiceAPI(instance(), instance<ProviderHttpClients>().standard, instance())
    }
    bindSingleton { MacOsSpeechBridge() }
    bindSingleton<LiveSpeechTranscriptionProvider> { MacOsSpeechAnalyzerLiveTranscriptionProvider(instance()) }
    bindSingleton<AmbientTranscriptionService>(overrides = true) {
        DefaultAmbientTranscriptionService(
            liveSpeechProvider = instance(),
            batchSpeechRecognitionProvider = instance(),
            audioSource = instance(),
            scope = instance(),
        )
    }
    bindSingleton<AmbientLocalLlm> {
        val localModels = instance<LocalModelAvailability>()
        val settingsProvider = instance<SettingsProvider>()
        LocalChatAmbientLocalLlm(instance<LocalChatAPI>()) {
            selectAmbientLocalModel(
                configuredModel = settingsProvider.ambientAnalysisModel,
                isModelAvailable = { it in localModels.availableGigaModels() },
                defaultLocalModel = localModels::defaultGigaModel,
            )
        }
    }
    bindSingleton<AmbientBlockAnalyzer>(overrides = true) { LocalLlmAmbientBlockAnalyzer(instance()) }
    bindSingleton { PolzaSpeechRecognitionProvider(instance(), instance()) }
    bindSingleton { OpenAISpeechRecognitionProvider(instance(), instance()) }
    bindSingleton { AiTunnelSpeechRecognitionProvider(instance(), instance()) }
    bindSingleton {
        MacOsSpeechRecognitionProvider(
            settingsProvider = instance(),
            bridge = instance(),
            languageProvider = instance(),
            liveSpeechProvider = instance(),
        )
    }
    if (WindowsWhisperSpeechProvider.isSupported()) {
        bindSingleton { WindowsWhisperSpeechProvider(instance(), instance<SouzPaths>().stateRoot, instance()) }
        bindSingleton<WindowsSpeechModelHost> { instance<WindowsWhisperSpeechProvider>() }
    }
    bindSingleton<SpeechRecognitionProvider> {
        ModelAwareSpeechRecognitionProvider(
            instance(), instance(), instance(), instance(), instance(),
            windowsSpeechProvider = instanceOrNull<WindowsWhisperSpeechProvider>(),
        )
    }
    bindSingleton<UserMessageClassifier>(tag = DiTags.TAG_API) {
        when (System.getenv("SOUZ_CLASSIFIER")?.trim()?.lowercase()) {
            null, "", "llm" -> ApiClassifier(instance())
            // Built per request, so invalid Jev configuration fails the request and reaches the fallbacks.
            "jev" -> UserMessageClassifier { body, categories ->
                JevClassifier(instance(), System.getenv("JEV_THRESHOLD")?.trim()?.toDouble() ?: 0.5).classify(body, categories)
            }
            else -> error("SOUZ_CLASSIFIER must be llm or jev")
        }
    }
    bindSingleton(tag = DiTags.TAG_LOCAL) { LocalRegexClassifier }

    // Skill OAuth needs a public HTTP callback endpoint, which only :backend exposes —
    // desktop never binds a SkillOAuthGateway, so these tools stay absent here.
    bindPortableRuntimeToolsFactory(includeSkillOAuthTools = false)
    bindRuntimeToolsFactory()
    bindSingleton {
        LlmBackedToolCatalog(
            llmApi = instance(),
            settingsProvider = instance(),
            filesToolUtil = instance(),
            webResearchClient = instance(),
            visionGateway = instance(),
            imageGenerationGateway = instance(),
        )
    }
    bindSingleton<AgentToolCatalog>(tag = DiTags.TAG_DESKTOP_TOOL_CATALOG) {
        val portableTools = mapOf(
            ToolCategory.CONFIG to listOf(
                instance<ToolSoundConfig>().toGiga(),
                instance<ToolSoundConfigDiff>().toGiga(),
                instance<ToolInstructionStore>().toGiga(),
            ),
            ToolCategory.DATA_ANALYTICS to listOf(
                instance<ToolUploadFile>().toGiga(),
                instance<ToolDownloadFile>().toGiga(),
            ),
            ToolCategory.TELEGRAM to listOf(
                instance<ToolTelegramReadInbox>().toGiga(),
                instance<ToolTelegramGetHistory>().toGiga(),
                instance<ToolTelegramSetState>().toGiga(),
                instance<ToolTelegramSend>().toGiga(),
                instance<ToolTelegramForward>().toGiga(),
                instance<ToolTelegramSearch>().toGiga(),
                instance<ToolTelegramSavedMessages>().toGiga(),
            ),
        )
        // These tools automate macOS apps and frameworks, so other hosts must not construct them.
        val macOsTools = if (MacAppEnvironment.isMac) {
            mapOf(
                ToolCategory.BROWSER to listOf(
                    instance<ToolCreateNewBrowserTab>().toGiga(),
                    instance<ToolSafariInfo>().toGiga(),
                    instance<ToolBrowserHotkeys>().toGiga(),
                    instance<ToolFocusOnTab>().toGiga(),
                    instance<ToolChromeInfo>().toGiga(),
                    instance<ToolOpenDefaultBrowser>().toGiga(),
                ),
                ToolCategory.NOTES to listOf(
                    instance<ToolOpenNote>().toGiga(),
                    instance<ToolCreateNote>().toGiga(),
                    instance<ToolDeleteNote>().toGiga(),
                    instance<ToolListNotes>().toGiga(),
                    instance<ToolSearchNotes>().toGiga(),
                ),
                ToolCategory.CALENDAR to listOf(
                    instance<ToolCalendarCreateEvent>().toGiga(),
                    instance<ToolCalendarDeleteEvent>().toGiga(),
                    instance<ToolCalendarListCalendars>().toGiga(),
                    instance<ToolCalendarListEvents>().toGiga(),
                ),
                ToolCategory.MAIL to listOf(
                    instance<ToolMailUnreadMessagesCount>().toGiga(),
                    instance<ToolMailListMessages>().toGiga(),
                    instance<ToolMailReadMessage>().toGiga(),
                    instance<ToolMailReplyMessage>().toGiga(),
                    instance<ToolMailSendNewMessage>().toGiga(),
                    instance<ToolMailSearch>().toGiga(),
                ),
                ToolCategory.TEXT_REPLACE to listOf(
                    instance<ToolGetClipboard>().toGiga(),
                    instance<ToolTextReplace>().toGiga(),
                    instance<ToolTextUnderSelection>().toGiga(),
                ),
                ToolCategory.DESKTOP to listOf(
                    instance<ToolTakeScreenshot>().toGiga(),
                    instance<ToolStartScreenRecording>().toGiga(),
                ),
            )
        } else {
            emptyMap()
        }
        val applications = if (MacAppEnvironment.isMac || windowsDesktop) {
            mapOf(ToolCategory.APPLICATIONS to listOf(instance<ToolShowApps>().toGiga(), instance<ToolOpen>().toGiga()))
        } else {
            emptyMap()
        }
        val windowsTools = if (windowsDesktop) {
            mapOf(
                ToolCategory.MAIL to instance<OutlookMail>().tools(),
                ToolCategory.CALENDAR to instance<OutlookCalendar>().tools(),
                ToolCategory.NOTES to instance<StickyNotes>().tools(),
                ToolCategory.BROWSER to listOf(
                    instance<ToolCreateNewBrowserTab>().toGiga(),
                    instance<ToolBrowserHotkeys>().toGiga(),
                    instance<ToolWindowsBrowserInfo>(tag = BrowserType.CHROME).toGiga(),
                    instance<ToolWindowsBrowserInfo>(tag = BrowserType.EDGE).toGiga(),
                    instance<ToolOpenDefaultBrowser>().toGiga(),
                ),
                ToolCategory.DESKTOP to listOf(instance<ToolTakeScreenshot>().toGiga()),
                ToolCategory.TEXT_REPLACE to listOf(
                    instance<ToolGetClipboard>().toGiga(),
                    instance<ToolTextReplace>().toGiga(),
                    instance<ToolTextUnderSelection>().toGiga(),
                ),
            )
        } else {
            emptyMap()
        }
        AgentToolCatalog(portableTools + macOsTools + applications + windowsTools)
    }
    bindSingleton {
        ToolsFactory(
            runtimeToolCatalog = instance<RuntimeToolsFactory>().catalog,
            llmBackedToolCatalog = instance(),
            desktopToolCatalog = instance(tag = DiTags.TAG_DESKTOP_TOOL_CATALOG),
            settingsProvider = instance(),
        )
    }
    bindSingleton<AgentToolCatalog> { instance<ToolsFactory>().catalog }
    import(fileSystemSkillRegistryDiModule())
    bindSingleton<ConversationKnowledgeStore> { SandboxConversationKnowledgeStore(instance()) }
    import(portableSkillToolsDiModule())
    import(
        agentDiModule(
            logObjectMapperTag = DiTags.TAG_LOG,
            apiClassifierTag = DiTags.TAG_API,
            localClassifierTag = DiTags.TAG_LOCAL,
            fallbackClassifierTag = FRIDA_FALLBACK_TAG,
        )
    )
    bindSingleton { TelegramBotController(instance(), instance(), speechRecognitionProvider = instance(), mailSendApproval = instance()) }
    bindSingleton<TelegramControlBot> { instance<TelegramBotController>() }
    bindSingleton { McpConfigProvider(instance()) }
    bindSingleton { McpClientManager(instance()) }
    bindSingleton<McpToolProvider> { instance<McpClientManager>() }
}
