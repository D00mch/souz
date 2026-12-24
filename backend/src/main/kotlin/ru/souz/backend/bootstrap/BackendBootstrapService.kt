package ru.souz.backend.bootstrap

import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.common.supportsChatModel
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.http.toDto
import ru.souz.backend.keys.repository.UserProviderKeyRepository
import ru.souz.backend.keys.service.ModelConnections
import ru.souz.backend.security.RequestIdentity
import ru.souz.backend.settings.service.UserSettingsService
import ru.souz.backend.settings.service.BackendSettingsProvider
import ru.souz.llms.LlmProvider

class BackendBootstrapService(
    private val settingsProvider: BackendSettingsProvider,
    private val userSettingsService: UserSettingsService,
    private val featureFlags: BackendFeatureFlags,
    private val modelConnections: ModelConnections,
    private val userProviderKeyRepository: UserProviderKeyRepository,
) {
    suspend fun response(identity: RequestIdentity): BootstrapResponse {
        val advertisedToolNames = userSettingsService.advertisedToolNames
        val userManagedProviders = userProviderKeyRepository.list(identity.userId)
            .mapNotNullTo(linkedSetOf()) { key ->
                key.provider.takeIf { it in BackendLlmSupport.userManagedKeyProviders }
            }
        val settings = userSettingsService.get(identity.userId, userManagedProviders, advertisedToolNames)
        val codexAvailable = settingsProvider.hasKey(LlmProvider.CODEX)
        val catalog = settingsProvider.namedModels
        return BootstrapResponse(
            user = BootstrapUser(id = identity.userId),
            features = featureFlags,
            capabilities = BootstrapCapabilities(
                models = BackendLlmSupport.chatModels
                    .filter { model ->
                        settingsProvider.supportsChatModel(model) && (model.provider != LlmProvider.CODEX || codexAvailable)
                    }
                    .map { model ->
                        BootstrapModelCapability(
                            provider = model.provider.name.lowercase(),
                            model = model.alias,
                            serverManagedKey = model.provider == LlmProvider.CODEX || settingsProvider.hasKey(model.provider),
                            userManagedKey = model.provider in userManagedProviders,
                        )
                    } + catalog.selections.mapNotNull { (name, stages) ->
                        if (!codexAvailable && catalog.requiresCodex(name)) return@mapNotNull null
                        BootstrapModelCapability(stages.first().provider.name.lowercase(), name, serverManagedKey = true, userManagedKey = false)
                    } + modelConnections.list(identity.userId).map {
                        BootstrapModelCapability("openai", it.alias, serverManagedKey = false, userManagedKey = true)
                    },
                tools = advertisedToolNames.map { toolName ->
                    BootstrapToolCapability(name = toolName, enabled = true)
                },
            ),
            settings = settings.toDto(),
        )
    }
}
