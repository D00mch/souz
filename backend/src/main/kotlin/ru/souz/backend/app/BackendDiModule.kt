package ru.souz.backend.app

import ru.souz.backend.keys.service.ModelConnections
import ru.souz.backend.client.ClientRestTransport
import ru.souz.backend.storage.postgres.PostgresClientDelivery
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zaxxer.hikari.HikariDataSource
import java.time.Clock
import java.util.UUID
import ru.souz.backend.plugins.*
import org.kodein.di.DI
import org.kodein.di.bindSingleton
import org.kodein.di.instance
import org.kodein.di.instanceOrNull
import ru.souz.backend.attachments.AttachmentCleanupWorker
import ru.souz.backend.attachments.AttachmentStorage
import ru.souz.backend.attachments.AttachmentVoice
import ru.souz.backend.attachments.BackendAttachmentAccess
import ru.souz.backend.attachments.PreparedAttachmentRuntime
import ru.souz.backend.attachments.PreparedAttachmentWorkspace
import ru.souz.backend.attachments.attachmentToolCatalog
import ru.souz.backend.attachments.S3AttachmentObjects
import ru.souz.backend.client.LiveClientToolDispatcher
import ru.souz.backend.storage.postgres.PostgresAttachmentRepository
import ru.souz.backend.metrics.BackendMetrics
import ru.souz.agent.knowledge.ConversationKnowledgeStore
import ru.souz.backend.hooks.HookDefinitions
import ru.souz.backend.hooks.HookService
import ru.souz.backend.hooks.HookStore
import ru.souz.backend.hooks.HookVerifier
import ru.souz.backend.personality.PersonalitySync
import ru.souz.backend.personality.PERSONALITY_SYNC_COMMAND
import ru.souz.backend.storage.postgres.PostgresConversationKnowledgeStore
import ru.souz.agent.skills.registry.SkillRegistryRepository
import ru.souz.agent.spi.AgentToolCatalog
import ru.souz.backend.agent.runtime.BackendSandboxScopeResolver
import ru.souz.backend.agent.runtime.BackendConversationTurnRunner
import ru.souz.backend.agent.runtime.BackendConversationRuntimeTurnRunner
import ru.souz.backend.agent.runtime.WaitingPhrases
import ru.souz.backend.agent.runtime.conversation.BackendConversationRuntimeFactory
import ru.souz.backend.agent.session.AgentStateRepository
import ru.souz.backend.bootstrap.BackendBootstrapService
import ru.souz.backend.channels.ChannelDeliveryService
import ru.souz.backend.channels.ChannelProviderRegistry
import ru.souz.backend.channels.PublicClientChannelProvider
import ru.souz.backend.channels.tool.BackendChannelToolCatalog
import ru.souz.backend.channels.tool.ToolListActiveChannels
import ru.souz.backend.channels.tool.ToolSendMessageToChannel
import ru.souz.backend.chat.repository.ChatRepository
import ru.souz.backend.hooks.ScheduledHookDispatch
import ru.souz.backend.scheduler.ToolCreateScheduledTask
import ru.souz.backend.scheduler.ToolDeleteScheduledTask
import ru.souz.backend.scheduler.ToolListScheduledTasks
import ru.souz.backend.chat.repository.MessageRepository
import ru.souz.backend.chat.service.ChatService
import ru.souz.backend.chat.service.MessageService
import ru.souz.backend.common.BackendToolCapabilityPolicy
import ru.souz.backend.client.BackendClientSkills
import ru.souz.backend.client.ClientThreadRuntimeRegistry
import ru.souz.backend.client.PublicClientService
import ru.souz.backend.client.ClientThreadRecoveryService
import ru.souz.backend.client.repository.ClientRequestRepository
import ru.souz.backend.config.NamedLlmConfig
import ru.souz.backend.config.SystemBackendConfigSource
import ru.souz.backend.config.loadNamedModels
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.backend.storage.postgres.PostgresModelConnections
import ru.souz.llms.runtime.JevClassifier
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.options.repository.OptionRepository
import ru.souz.backend.options.service.OptionService
import ru.souz.backend.events.repository.AgentEventRepository
import ru.souz.backend.events.bus.AgentEventBus
import ru.souz.backend.events.service.AgentEventService
import ru.souz.backend.execution.repository.AgentExecutionRepository
import ru.souz.backend.execution.service.AgentExecutionFinalizer
import ru.souz.backend.execution.service.AgentExecutionLauncher
import ru.souz.backend.execution.service.AgentExecutionRequestFactory
import ru.souz.backend.execution.service.AgentExecutionService
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.keys.repository.UserProviderKeyRepository
import ru.souz.backend.keys.service.UserProviderKeyService
import ru.souz.backend.llm.ProviderCredentialResolver
import ru.souz.backend.llm.StoredProviderCredentialResolver
import ru.souz.backend.llm.quota.ExecutionQuotaManager
import ru.souz.backend.memory.hindsight.HindsightConversationMemoryRuntime
import ru.souz.backend.memory.hindsight.HistoryMemoryWorker
import ru.souz.backend.memory.hindsight.ToolForgetAllMemory
import ru.souz.backend.memory.hindsight.ToolForgetMemoryFact
import ru.souz.backend.storage.postgres.PostgresHistoryMemoryRepository
import ru.souz.backend.onboarding.BackendOnboardingService
import ru.souz.backend.settings.repository.BackendServerPreferenceStore
import ru.souz.backend.settings.repository.UserSettingsRepository
import ru.souz.backend.settings.service.BackendSettingsProvider
import ru.souz.backend.settings.service.EffectiveSettingsResolver
import ru.souz.backend.settings.service.UserSettingsService
import ru.souz.backend.storage.postgres.PostgresAgentEventRepository
import ru.souz.backend.storage.postgres.PostgresAgentExecutionRepository
import ru.souz.backend.storage.postgres.PostgresAgentStateRepository
import ru.souz.backend.storage.postgres.PostgresBackendServerPreferenceStore
import ru.souz.backend.storage.postgres.PostgresChatRepository
import ru.souz.backend.storage.postgres.PostgresClientRequestRepository
import ru.souz.backend.storage.postgres.PostgresOptionRepository
import ru.souz.backend.storage.postgres.PostgresDataSourceFactory
import ru.souz.backend.storage.postgres.PostgresReadinessProbe
import ru.souz.backend.storage.postgres.PostgresMessageRepository
import ru.souz.backend.storage.postgres.PostgresToolCallRepository
import ru.souz.backend.storage.postgres.PostgresUserRepository
import ru.souz.backend.storage.postgres.PostgresUserProviderKeyRepository
import ru.souz.backend.storage.postgres.PostgresUserSettingsRepository
import ru.souz.backend.toolcall.repository.ToolCallRepository
import ru.souz.backend.user.repository.UserRepository
import ru.souz.db.SettingsProvider
import ru.souz.llms.codex.CodexOAuthService
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.giga.toGiga
import ru.souz.memory.ConversationMemoryRuntime
import ru.souz.memory.NoopConversationMemoryRuntime
import ru.souz.agent.skills.SkillClassifier
import ru.souz.runtime.di.FRIDA_FALLBACK_TAG
import ru.souz.runtime.di.runtimeProviderHttpDiModule
import ru.souz.runtime.files.FilesToolUtil
import ru.souz.skills.registry.fileSystemSkillRegistryDiModule
import ru.souz.skilloauth.impl.SkillOAuthGatewayImpl
import ru.souz.jobs.JobService
import ru.souz.jobs.impl.PostgresJobService
import ru.souz.tool.RuntimeToolsFactory
import ru.souz.tool.ToolCategory
import ru.souz.tool.runtimeToolsDiModule
import ru.souz.tool.skillRuntimeToolsDiModule
import ru.souz.tool.knowledge.ToolGetKnowledge
import ru.souz.tool.knowledge.ToolSearchKnowledge
import ru.souz.tool.memory.ToolSearchMemory
import ru.souz.tool.skills.SkillCommandExecutor
import ru.souz.tool.web.internal.WebResearchClient
import ru.souz.backend.attachments.ImageGeneration
import ru.souz.backend.client.ClientImages
import ru.souz.backend.llm.ImageModelRoute
import ru.souz.backend.llm.resolveVisionRoute

internal object BackendDiTags {
    const val LOG_OBJECT_MAPPER = "backendLogObjectMapper"
    const val MERGED_TOOL_CATALOG = "backendMergedToolCatalog"
    const val HOST_OAUTH = "backendHostOAuth"
}

/** Backend Kodein module that wires HTTP services to the shared JVM runtime. */
fun backendDiModule(
    systemPrompt: String,
    appConfig: BackendAppConfig,
    dataSourceFactory: ((BackendPostgresConfig) -> HikariDataSource)? = null,
): DI.Module = DI.Module("backend") {
    bindSingleton<ObjectMapper>(tag = BackendDiTags.LOG_OBJECT_MAPPER) {
        jacksonObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .enable(SerializationFeature.INDENT_OUTPUT)
    }

    import(
        runtimeToolsDiModule(
            scopeResolver = BackendSandboxScopeResolver,
            preparedAttachmentsEnabled = appConfig.attachments != null,
        )
    )
    import(runtimeProviderHttpDiModule())
    import(fileSystemSkillRegistryDiModule())
    import(skillRuntimeToolsDiModule())
    val skillOAuthConfig = SkillOAuthBackendConfig.from(appConfig)
    import(skillOAuthBackendModule(skillOAuthConfig))
    bindSingleton { appConfig.mcpProfiles.withOAuth(instanceOrNull(tag = BackendDiTags.HOST_OAUTH)) }

    bindSingleton { BackendApplicationScope() }
    bindSingleton { PluginFailureSignal() }
    appConfig.pluginArtifacts?.let { config ->
        bindSingleton { PostgresPluginRepository(instance<HikariDataSource>()) }
        bindSingleton { S3PluginArtifacts(config) }
        bindSingleton { PluginServices(instance(), instanceOrNull(), instance(), instanceOrNull()) }
        bindSingleton {
            val failure = instance<PluginFailureSignal>()
            BackendPluginRuntime(instance(), instance(), instance(), appConfig.plugins,
                registry = instance<BackendMetrics>().registry, onFatal = { failure.requestRestart() })
        }
        appConfig.pluginAdminToken?.let { token ->
            bindSingleton {
                PluginAdministration(instance(), instance(), instance(), token, appConfig.plugins, instance<BackendPluginRuntime>().replicaId)
            }
        }
    }
    bindSingleton<Clock> { Clock.systemUTC() }
    bindSingleton { PreparedAttachmentRuntime(instance()) }
    appConfig.attachments?.let { config ->
        bindSingleton { S3AttachmentObjects(config) }
        bindSingleton { PostgresAttachmentRepository(instance<HikariDataSource>(), config.saveBudget, instance()) }
        bindSingleton { AttachmentStorage(config, instance(), instance(), instance()) }
        bindSingleton { AttachmentCleanupWorker(instance()) }
        bindSingleton { PreparedAttachmentWorkspace(instance<HikariDataSource>(), instance(), instance(), instance()) }
        bindSingleton { BackendAttachmentAccess(instance(), instance(), instance()) }
        bindSingleton { AttachmentVoice(config, instance(), instance(), instance(), instance<ProviderHttpClients>().standard,
            instance<HikariDataSource>(), instance(), instance()) }
        bindSingleton { ImageGeneration(instance(), instance<HikariDataSource>()) }
        bindSingleton { ClientImages(instance()) }
    }
    bindSingleton<BackendFeatureFlags> { appConfig.featureFlags }
    bindSingleton { BackendMetrics() }
    bindSingleton<HikariDataSource> {
        val metrics = instance<BackendMetrics>()
        (dataSourceFactory?.invoke(appConfig.postgres)
            ?: PostgresDataSourceFactory.create(appConfig.postgres, metrics.registry))
            .also {
                metrics.executions.bindDatabase(it)
                metrics.historyMemory.bindDatabase(it)
            }
    }
    bindSingleton {
        PostgresJobService(instance<HikariDataSource>()).also { it.bindMetrics(instance<BackendMetrics>().registry) }
    }
    bindSingleton<JobService> { instance<PostgresJobService>() }
    bindSingleton { PostgresReadinessProbe(instance<HikariDataSource>()) }
    bindSingleton<BackendServerPreferenceStore> {
        PostgresBackendServerPreferenceStore(instance())
    }
    bindSingleton { SystemBackendConfigSource.loadNamedModels() }
    bindSingleton { ImageModelRoute(appConfig.imageModel, instance()) }
    bindSingleton {
        BackendSettingsProvider(
            preferenceStore = instance(),
            namedModels = instance(),
        )
    }
    bindSingleton<SettingsProvider> { instance<BackendSettingsProvider>() }
    bindSingleton<UserRepository> { PostgresUserRepository(instance()) }
    bindSingleton<ChatRepository> { PostgresChatRepository(instance()) }
    bindSingleton<ConversationKnowledgeStore> { PostgresConversationKnowledgeStore(instance<HikariDataSource>()) }
    bindSingleton<ClientRequestRepository> {
        PostgresClientRequestRepository(
            dataSource = instance(),
            localRuntimeOwner = instance<ClientThreadRuntimeRegistry>().runtimeOwner,
            captureHistoryMemory = appConfig.hindsightApiUrl != null,
            clock = instance(),
            metrics = instance(),
            attachmentRuntimeId = instance<PreparedAttachmentRuntime>().id,
        )
    }
    bindSingleton<MessageRepository> { PostgresMessageRepository(instance()) }
    bindSingleton<AgentStateRepository> { PostgresAgentStateRepository(instance()) }
    bindSingleton<AgentExecutionRepository> {
        PostgresAgentExecutionRepository(instance(), instance(), instance<PreparedAttachmentRuntime>().id)
    }
    bindSingleton<OptionRepository> { PostgresOptionRepository(instance()) }
    bindSingleton<AgentEventRepository> { PostgresAgentEventRepository(instance()) }
    bindSingleton<ToolCallRepository> { PostgresToolCallRepository(instance()) }
    bindSingleton<UserSettingsRepository> { PostgresUserSettingsRepository(instance()) }
    bindSingleton {
        ModelConnections(
            PostgresModelConnections(instance<HikariDataSource>()),
            requireNotNull(appConfig.masterKey),
            instance<ProviderHttpClients>().externalModels,
            instance(),
            instance(),
        )
    }
    bindSingleton<UserProviderKeyRepository> { PostgresUserProviderKeyRepository(instance()) }
    bindSingleton {
        // Each AuthorizationCodeOAuthClient and SkillOAuthGatewayImpl owns its own Ktor CIO
        // HttpClient (a selector-manager thread pool each); without closing them here they leak
        // past backend shutdown.
        BackendRuntimeResources(
            cancelAndJoinApplicationWork = {
                instance<BackendApplicationScope>().cancelAndJoin()
                instance<PreparedAttachmentRuntime>().close()
            },
            closeProviderClients = {
                instance<ProviderHttpClients>().close()
                instance<ClientRestTransport>().close()
                instanceOrNull<ClientImages>()?.close()
            },
            closeSkillOAuthClients = {
                skillOAuthConfig?.providers?.values.orEmpty().filterIsInstance<AutoCloseable>().forEach { it.close() }
                instanceOrNull<SkillOAuthGatewayImpl>(tag = BackendDiTags.HOST_OAUTH)?.close()
            },
            closeDataSource = {
                instance<HikariDataSource>().close()
                instance<BackendMetrics>().close()
            },
            closeAttachmentStorage = { instanceOrNull<S3AttachmentObjects>()?.close() },
            shutdownPlugins = { instanceOrNull<BackendPluginRuntime>()?.shutdown() ?: true },
            pluginDidNotDrain = { instance<PluginFailureSignal>().requestRestart() },
            closePluginServices = {
                instanceOrNull<PluginServices>()?.close()
                instanceOrNull<S3PluginArtifacts>()?.close()
            },
        )
    }
    bindSingleton { AgentEventBus(instance()) }
    bindSingleton { PostgresClientDelivery(instance<HikariDataSource>()) }
    bindSingleton { ClientRestTransport(appConfig.clientRest, instance(), instance(), instance()) }
    bindSingleton {
        appConfig.clientRest.ownerOrigin?.let { ClientThreadRuntimeRegistry("$it#${UUID.randomUUID()}") }
            ?: ClientThreadRuntimeRegistry()
    }
    bindSingleton {
        UserProviderKeyService(
            repository = instance(),
            masterKey = appConfig.masterKey ?: error("Master key is required."),
        )
    }
    bindSingleton {
        AgentEventService(
            chatRepository = instance(),
            eventRepository = instance(),
            eventBus = instance(),
            clientRestProgress = instance<ClientRestTransport>()::onProgress,
        )
    }
    bindSingleton { ExecutionQuotaManager(appConfig.llmLimits) }
    bindSingleton { HookStore(instance<HikariDataSource>(), appConfig.hooks) }
    bindSingleton { HookDefinitions(instance(), appConfig.hooks) }
    bindSingleton { HookVerifier(appConfig.hooks, instance()) }
    bindSingleton {
        HookService(
            config = appConfig.hooks,
            definitions = instance(),
            store = instance(),
            executions = instance(),
            executionService = instance(),
            messages = instance(),
            verifier = instance(),
            attachmentStorage = instanceOrNull(),
            scheduled = instance(),
            jobs = instance(),
        )
    }
    bindSingleton<ProviderCredentialResolver> {
        StoredProviderCredentialResolver(
            baseSettingsProvider = instance(),
            userProviderKeyService = instance(),
        )
    }
    bindSingleton {
        EffectiveSettingsResolver(
            baseSettingsProvider = instance(),
            userSettingsRepository = instance(),
            userProviderKeyRepository = instance(),
            modelConnections = instance(),
            featureFlags = instance(),
            toolCatalog = instance<AgentToolCatalog>(tag = BackendDiTags.MERGED_TOOL_CATALOG),
            pluginToolCatalog = { instanceOrNull<BackendPluginRuntime>()?.snapshot?.catalog ?: AgentToolCatalog() },
        )
    }
    bindSingleton {
        UserSettingsService(
            userSettingsRepository = instance(),
            effectiveSettingsResolver = instance(),
            mcpProfiles = instance(),
            mcpHttpClient = instance<ProviderHttpClients>().mcp,
        )
    }
    bindSingleton {
        BackendOnboardingService(
            bootstrapService = instance(),
            userSettingsRepository = instance(),
            userSettingsService = instance(),
        )
    }
    bindSingleton {
        ChatService(
            chatRepository = instance(),
            messageRepository = instance(),
            serverToolNames = instance<AgentToolCatalog>(tag = BackendDiTags.MERGED_TOOL_CATALOG)
                .toolsByCategory.values.flatMap { it.keys }.toSet() + BackendToolCapabilityPolicy.executionBoundToolNames,
        )
    }
    bindSingleton { LiveClientToolDispatcher(instance(), instance(), instance()) }
    bindSingleton { PersonalitySync(instance(), instance(), instance(), instance()) }
    bindSingleton {
        BackendClientSkills(
            rest = instance(),
            liveTools = instance(),
            registry = instance(),
            eventService = instance(),
            chatRepository = instance(),
            controlCommandNames = setOf(PERSONALITY_SYNC_COMMAND),
            metrics = instance(),
        )
    }
    bindSingleton<ConversationMemoryRuntime> {
        val hindsightUrl = appConfig.hindsightApiUrl
        if (hindsightUrl != null) {
            HindsightConversationMemoryRuntime(
                httpClient = instance<ProviderHttpClients>().standard,
                baseUrl = hindsightUrl,
                metrics = instance(),
                apiToken = appConfig.hindsightApiToken,
                clock = instance(),
                retainAsync = appConfig.hindsightRetainAsync,
            )
        } else {
            NoopConversationMemoryRuntime
        }
    }
    if (appConfig.hindsightApiUrl != null) {
        bindSingleton { PostgresHistoryMemoryRepository(instance(), instance(), instance()) }
        bindSingleton {
            HistoryMemoryWorker(instance(), instance<ConversationMemoryRuntime>() as HindsightConversationMemoryRuntime, instance())
        }
        bindSingleton { ToolForgetMemoryFact(instance<ConversationMemoryRuntime>() as HindsightConversationMemoryRuntime, instance()) }
        bindSingleton {
            ToolForgetAllMemory(instance<ConversationMemoryRuntime>() as HindsightConversationMemoryRuntime, instance(), instance(), instance())
        }
    }
    bindSingleton { WaitingPhrases.load() }
    bindSingleton<TaskComplexityClassifier> {
        JevClassifier(instance(), waitCategories = instance<WaitingPhrases>().categories.mapValues { it.value.description },
            waitCategoryThreshold = appConfig.jevWaitCategoryThreshold)
    }
    bindSingleton {
        BackendConversationRuntimeFactory(
            userSettingsRepository = instance(),
            mcpProfiles = instance(),
            personalitySync = instance(),
            llmConfig = instance(),
            skillClassifier = instance(),
            fallbackSkillClassifier = instanceOrNull<SkillClassifier>(tag = FRIDA_FALLBACK_TAG),
            // Routing needs Jev: a configured routing block without JEV_TOKEN fails at startup.
            complexityClassifier = instance<NamedLlmConfig>().routing?.let { instance<TaskComplexityClassifier>() },
            baseSettingsProvider = instance(),
            credentialResolver = instance(),
            retryPolicy = appConfig.providerRetryPolicy,
            attachmentHistoryLimit = appConfig.attachmentHistoryLimit,
            imageModel = instance(),
            visionModel = appConfig.visionModel,
            imageGeneration = instanceOrNull(),
            voice = instanceOrNull(),
            attachmentStorage = instanceOrNull(),
            providerHttpClients = instance(),
            providerApiOverride = instanceOrNull(),
            codexOAuthService = instance<CodexOAuthService>(),
            agentStateRepository = instance(),
            messageRepository = instance(),
            logObjectMapper = instance(BackendDiTags.LOG_OBJECT_MAPPER),
            systemPrompt = systemPrompt,
            policyPrompt = appConfig.policyPrompt,
            toolCatalog = instance<AgentToolCatalog>(tag = BackendDiTags.MERGED_TOOL_CATALOG),
            clientSkills = instance(),
            skillBundleProvider = instance<SkillRegistryRepository>(),
            commandExecutor = instance<SkillCommandExecutor>(),
            filesToolUtil = instance<FilesToolUtil>(),
            webResearchClient = instance<WebResearchClient>(),
            getKnowledgeTool = instance<ToolGetKnowledge>(),
            searchKnowledgeTool = instance<ToolSearchKnowledge>(),
            searchMemoryTool = instance<ToolSearchMemory>(),
            forgetMemoryTools = listOfNotNull(instanceOrNull<ToolForgetMemoryFact>(), instanceOrNull<ToolForgetAllMemory>()),
            knowledgeStore = instance<ConversationKnowledgeStore>(),
            agentBackgroundScope = instance<BackendApplicationScope>(),
            memoryRuntime = instance<ConversationMemoryRuntime>(),
            automaticMemoryRecall = appConfig.featureFlags.wsAutomaticMemoryRecall,
            hookStore = instance(),
            executionQuotas = instance(),
            metrics = instance(),
        )
    }
    bindSingleton {
        AgentExecutionRequestFactory(
            effectiveSettingsResolver = instance(),
            clientThreadRegistry = instance(),
            modelRouting = instance<NamedLlmConfig>().routing,
            plugins = instanceOrNull(),
        )
    }
    bindSingleton<BackendConversationTurnRunner> {
        BackendConversationRuntimeTurnRunner(instance(), instance(), instanceOrNull())
    }
    bindSingleton {
        AgentExecutionFinalizer(
            executionRepository = instance(),
            turnRunner = instance(),
            clientThreadRegistry = instance(),
        )
    }
    bindSingleton {
        AgentExecutionLauncher(
            executionScope = instance<BackendApplicationScope>(),
            executionRepository = instance(),
            clientThreadRegistry = instance(),
        )
    }
    bindSingleton {
        AgentExecutionService(
            chatRepository = instance(),
            messageRepository = instance(),
            executionRepository = instance(),
            optionRepository = instance(),
            eventService = instance(),
            toolCallRepository = instance(),
            requestFactory = instance(),
            finalizer = instance(),
            launcher = instance(),
            optionsEnabled = appConfig.featureFlags.options,
            hookStore = instance(),
            hookConfig = appConfig.hooks,
            waitingPhrases = instance(),
        )
    }
    bindSingleton {
        ChannelDeliveryService(
            chatRepository = instance(),
            messageRepository = instance(),
            eventService = instance(),
            attachmentRepository = instanceOrNull(),
        )
    }
    bindSingleton {
        PublicClientChannelProvider(
            chatRepository = instance(),
            deliveryService = instance(),
            attachmentStorage = instanceOrNull(),
        )
    }
    bindSingleton {
        ChannelProviderRegistry(listOf(instance<PublicClientChannelProvider>()))
    }
    bindSingleton { ToolListActiveChannels(registry = instance()) }
    bindSingleton { ToolSendMessageToChannel(registry = instance()) }
    bindSingleton { BackendChannelToolCatalog(instance(), instance()) }
    bindSingleton<AgentToolCatalog>(tag = BackendDiTags.MERGED_TOOL_CATALOG) {
        AgentToolCatalog.compose(
            instance<RuntimeToolsFactory>().catalog,
            instance<BackendChannelToolCatalog>().catalog,
            instanceOrNull<BackendAttachmentAccess>()?.let { attachmentToolCatalog(it, instance()) } ?: AgentToolCatalog(),
            AgentToolCatalog(mapOf(ToolCategory.SCHEDULING to listOf(
                ToolCreateScheduledTask(instance(), instance(), instance(), appConfig.scheduledTasks, instance()).toGiga(),
                ToolListScheduledTasks(instance()).toGiga(),
                ToolDeleteScheduledTask(instance()).toGiga(),
            ))),
        )
    }
    bindSingleton {
        ScheduledHookDispatch(
            chats = instance(),
            executions = instance(),
            launcher = instance(),
            scope = instance<BackendApplicationScope>(),
            config = appConfig.scheduledTasks,
            clock = instance(),
            metrics = instance(),
        )
    }
    bindSingleton {
        OptionService(
            optionRepository = instance(),
            executionService = instance(),
            featureFlags = instance(),
        )
    }
    bindSingleton {
        MessageService(
            chatRepository = instance(),
            messageRepository = instance(),
            executionService = instance(),
        )
    }
    bindSingleton {
        PublicClientService(
            namedModelNames = instance<NamedLlmConfig>().selections.keys,
            clientImages = instanceOrNull(),
            chatRepository = instance(),
            executionRepository = instance(),
            clientRequestRepository = instance(),
            executionService = instance(),
            registry = instance(),
            applicationScope = instance<BackendApplicationScope>(),
            attachmentStorage = instanceOrNull(),
        )
    }
    bindSingleton {
        ClientThreadRecoveryService(
            executionRepository = instance(),
            eventService = instance(),
            clock = instance(),
        )
    }
    bindSingleton {
        BackendBootstrapService(
            settingsProvider = instance(),
            userSettingsService = instance(),
            featureFlags = instance(),
            userProviderKeyRepository = instance(),
            modelConnections = instance(),
        )
    }
    bindSingleton {
        // Validate image selection before constructing HTTP dependencies or accepting text turns.
        instance<ImageModelRoute>()
        instance<NamedLlmConfig>().resolveVisionRoute(appConfig.visionModel)
        val featureFlags = instance<BackendFeatureFlags>()
        val settingsResolver = instance<EffectiveSettingsResolver>()
        val userRepository = instance<UserRepository>()
        BackendHttpDependencies(
            clientRestTransport = instance(),
            clientDelivery = instance(),
            jobService = instance(),
            personalitySync = instance(),
            bootstrapService = instance(),
            metrics = instance(),
            skillOAuthGatewayImpl = instanceOrNull(tag = BackendDiTags.HOST_OAUTH),
            onboardingService = instance(),
            userSettingsService = instance(),
            providerKeyService = instance(),
            modelConnections = instance(),
            chatService = instance(),
            messageService = instance(),
            executionService = instance(),
            optionService = instance(),
            eventService = instance(),
            publicClientService = instance(),
            hookService = instance(),
            pluginAdministration = instanceOrNull(),
            featureFlags = featureFlags,
            readinessProbe = instance(),
            selectedModel = { settingsResolver.defaultModel() },
            trustedProxyToken = { appConfig.server.proxyToken },
            ensureTrustedUser = userRepository::ensureUser,
        )
    }
}
