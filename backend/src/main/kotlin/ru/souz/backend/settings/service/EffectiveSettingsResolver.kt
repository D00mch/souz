package ru.souz.backend.settings.service

import io.ktor.http.HttpStatusCode
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import ru.souz.agent.spi.AgentToolCatalog
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.common.BackendToolCapabilityPolicy
import ru.souz.backend.common.supportsChatModel
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.config.NamedLlmModel
import ru.souz.backend.config.isExternalModel
import ru.souz.backend.keys.repository.UserProviderKeyRepository
import ru.souz.backend.keys.service.ModelConnections
import ru.souz.backend.settings.model.EffectiveUserSettings
import ru.souz.backend.settings.model.ToolPermission
import ru.souz.backend.settings.model.UserMcpServer
import ru.souz.backend.settings.model.UserSettings
import ru.souz.backend.settings.repository.UserSettingsRepository
import ru.souz.llms.findLLMModel
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.http.invalidV1Request
import ru.souz.llms.LLMModel
import ru.souz.llms.LlmProvider

data class UserSettingsOverrides(
    val defaultModel: String? = null,
    val temperature: Float? = null,
    val locale: Locale? = null,
    val timeZone: ZoneId? = null,
    val systemPrompt: String? = null,
    val enabledTools: Set<String>? = null,
    val showToolEvents: Boolean? = null,
    val streamingMessages: Boolean? = null,
    val narrateSteps: Boolean? = null,
    val intermediateMessages: Boolean? = null,
    val interfaceLanguage: String? = null,
    val requestTimeoutMillis: Long? = null,
    val useFewShotExamples: Boolean? = null,
    val toolPermissions: Map<String, ToolPermission>? = null,
    val mcp: Map<String, UserMcpServer>? = null,
)

class EffectiveSettingsResolver(
    private val baseSettingsProvider: BackendSettingsProvider,
    private val userSettingsRepository: UserSettingsRepository,
    private val userProviderKeyRepository: UserProviderKeyRepository,
    private val featureFlags: BackendFeatureFlags,
    private val toolCatalog: AgentToolCatalog,
    private val modelConnections: ModelConnections? = null,
    private val pluginToolCatalog: () -> AgentToolCatalog = { AgentToolCatalog() },
) {
    val namedModels = baseSettingsProvider.namedModels
    val namedModelNames get() = namedModels.selections.keys
    val advertisedToolNames: Set<String> get() = advertisedToolNames(pluginToolCatalog())

    fun advertisedToolNames(pluginCatalog: AgentToolCatalog): Set<String> =
        BackendToolCapabilityPolicy.advertisedToolNames(toolCatalog, pluginCatalog)

    internal suspend fun defaultModel(): String = normalizeModel(baseSettingsProvider.configuredChatModel?.alias, { emptySet() })

    internal suspend fun externalModel(userId: String, alias: String, snapshot: String?) =
        if (isExternalModel(alias)) modelConnections?.resolve(userId, alias, snapshot) else null

    private fun unavailableModel(model: String): Nothing =
        throw BackendV1Exception(HttpStatusCode.BadRequest, "saved_model_unavailable", "Unknown configured model: $model.")

    suspend fun isSelectableDefaultModel(userId: String, model: String): Boolean =
        if (isExternalModel(model)) modelConnections?.contains(userId, model) == true
        else if (model in namedModelNames) namedModelAvailable(model)
        else findLLMModel(model)?.let { isSelectableModel(it) { loadUserManagedProviders(userId) } } == true

    suspend fun resolve(
        userId: String,
        requestOverrides: UserSettingsOverrides? = null,
        userManagedProviders: Set<LlmProvider>? = null,
        availableToolNames: Set<String> = advertisedToolNames,
    ): EffectiveUserSettings {
        val persisted = storedSettings(userId)
        requireAvailableConnection(userId, requestOverrides?.defaultModel ?: persisted.defaultModel)
        return effectiveSettings(persisted, requestOverrides, userManagedProviders, availableToolNames)
    }

    internal suspend fun resolveForPatch(updated: UserSettings, requestedModel: String?): EffectiveUserSettings {
        if (requestedModel == null) {
            requireAvailableConnection(updated.userId, updated.defaultModel)
        } else if (!isSelectableDefaultModel(updated.userId, requestedModel)) {
            throw invalidV1Request("defaultModel must be available to the current user.")
        }
        return effectiveSettings(updated)
    }

    internal suspend fun resolveForTurn(
        userId: String,
        overrides: UserSettingsOverrides,
        availableToolNames: Set<String>,
    ): Pair<EffectiveUserSettings, NamedLlmModel.OpenAI?> {
        val settings = effectiveSettings(storedSettings(userId), overrides, availableToolNames = availableToolNames)
        val model = settings.defaultModel
        val external = externalModel(userId, model, snapshot = null)
        if (external == null && isExternalModel(model)) unavailableModel(model)
        return settings to external
    }

    private suspend fun storedSettings(userId: String) =
        userSettingsRepository.get(userId) ?: userSettingsRepository.save(defaultsFor(userId))

    private suspend fun requireAvailableConnection(userId: String, model: String?) {
        if (model != null && isExternalModel(model) && modelConnections?.contains(userId, model) != true) unavailableModel(model)
    }

    private suspend fun effectiveSettings(
        persisted: UserSettings,
        requestOverrides: UserSettingsOverrides? = null,
        userManagedProviders: Set<LlmProvider>? = null,
        availableToolNames: Set<String> = advertisedToolNames,
    ): EffectiveUserSettings {
        val userId = persisted.userId
        var loadedProviders = userManagedProviders
        val providers: suspend () -> Set<LlmProvider> = {
            loadedProviders ?: loadUserManagedProviders(userId).also { loadedProviders = it }
        }

        val defaultLocale = baseSettingsProvider.defaultLocale
        val locale = (requestOverrides?.locale ?: persisted.locale)?.takeIf { it.language.isNotBlank() } ?: defaultLocale
        val timeZone = requestOverrides?.timeZone ?: persisted.timeZone ?: ZoneId.systemDefault()
        val interfaceLanguage = normalizeInterfaceLanguage(
            requestOverrides?.interfaceLanguage
                ?: persisted.interfaceLanguage
                ?: defaultLocale.language
        )
        val requestTimeoutMillis = normalizeRequestTimeoutMillis(
            requestOverrides?.requestTimeoutMillis
                ?: persisted.requestTimeoutMillis
                ?: baseSettingsProvider.requestTimeoutMillis
        )
        val defaultModel = normalizeModel(
            model = requestOverrides?.defaultModel ?: persisted.defaultModel ?: baseSettingsProvider.configuredChatModel?.alias,
            userManagedProviders = providers,
            owner = userId,
        )
        val enabledTools = normalizeEnabledTools(requestOverrides?.enabledTools ?: persisted.enabledTools, availableToolNames)
        val showToolEventsPreference = requestOverrides?.showToolEvents ?: persisted.showToolEvents ?: true
        val streamingPreference = requestOverrides?.streamingMessages
            ?: persisted.streamingMessages
            ?: baseSettingsProvider.useStreaming
        val useFewShotExamples = requestOverrides?.useFewShotExamples
            ?: persisted.useFewShotExamples
            ?: DEFAULT_BACKEND_USE_FEW_SHOT_EXAMPLES

        return EffectiveUserSettings(
            userId = userId,
            reasoningEffort = persisted.reasoningEffort,
            defaultModel = defaultModel,
            hasSavedDefaultModel = persisted.defaultModel != null,
            temperature = requestOverrides?.temperature ?: persisted.temperature ?: baseSettingsProvider.temperature,
            locale = locale,
            timeZone = timeZone,
            systemPrompt = requestOverrides?.systemPrompt ?: persisted.systemPrompt,
            enabledTools = enabledTools,
            showToolEvents = featureFlags.toolEvents && showToolEventsPreference,
            streamingMessages = featureFlags.streamingMessages && streamingPreference,
            narrateSteps = requestOverrides?.narrateSteps ?: persisted.narrateSteps ?: false,
            intermediateMessages = requestOverrides?.intermediateMessages ?: persisted.intermediateMessages ?: true,
            interfaceLanguage = interfaceLanguage,
            requestTimeoutMillis = requestTimeoutMillis,
            useFewShotExamples = useFewShotExamples,
            toolPermissions = requestOverrides?.toolPermissions ?: persisted.toolPermissions,
            mcp = requestOverrides?.mcp ?: persisted.mcp,
        )
    }

    private fun defaultsFor(userId: String): UserSettings {
        val locale = baseSettingsProvider.defaultLocale
        val now = Instant.now()
        return UserSettings(
            userId = userId,
            temperature = baseSettingsProvider.temperature,
            locale = locale,
            timeZone = ZoneId.systemDefault(),
            systemPrompt = null,
            showToolEvents = true,
            streamingMessages = baseSettingsProvider.useStreaming,
            interfaceLanguage = locale.language,
            requestTimeoutMillis = normalizeRequestTimeoutMillis(baseSettingsProvider.requestTimeoutMillis),
            useFewShotExamples = DEFAULT_BACKEND_USE_FEW_SHOT_EXAMPLES,
            toolPermissions = emptyMap(),
            mcp = emptyMap(),
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun normalizeEnabledTools(enabledTools: Set<String>?, available: Set<String>): Set<String> =
        (enabledTools ?: available).filterTo(linkedSetOf()) {
            it in available || BackendToolCapabilityPolicy.isPluginToolName(it)
        }

    private suspend fun normalizeModel(
        model: String?,
        userManagedProviders: suspend () -> Set<LlmProvider>,
        owner: String? = null,
    ): String {
        if (owner != null && model != null && isExternalModel(model)) return model
        if (model != null && model in namedModelNames) return model
        val builtin = model?.let { findLLMModel(it) ?: throw invalidV1Request("Unknown configured model: $it.") }
        if (builtin?.provider == LlmProvider.GIGA) return builtin.alias
        return builtin?.withConfiguredOpenAiCompatibleChatModel()
            ?.takeIf { isSelectableModel(it, userManagedProviders) }?.alias
            ?: BackendLlmSupport.defaultModelOrder.firstOrNull { isSelectableModel(it, userManagedProviders) }?.alias
            ?: namedModelNames.firstOrNull(::namedModelAvailable)
            ?: owner?.let { modelConnections?.list(it)?.firstOrNull()?.alias }
            ?: BackendLlmSupport.fallbackChatModel.alias
    }

    private fun namedModelAvailable(name: String) =
        !namedModels.requiresCodex(name) || baseSettingsProvider.hasKey(LlmProvider.CODEX)

    private suspend fun loadUserManagedProviders(userId: String): Set<LlmProvider> =
        userProviderKeyRepository.list(userId)
            .mapNotNullTo(linkedSetOf()) { key ->
                key.provider.takeIf { it in BackendLlmSupport.userManagedKeyProviders }
            }

    private suspend fun isSelectableModel(
        model: LLMModel,
        userManagedProviders: suspend () -> Set<LlmProvider>,
    ): Boolean = baseSettingsProvider.supportsChatModel(model) &&
        (baseSettingsProvider.hasKey(model.provider) ||
            model.provider in BackendLlmSupport.userManagedKeyProviders && model.provider in userManagedProviders())

    private fun LLMModel.withConfiguredOpenAiCompatibleChatModel(): LLMModel =
        if (provider == LlmProvider.OPENAI && baseSettingsProvider.supportsChatModel(LLMModel.OpenAICompatibleCustom)) {
            LLMModel.OpenAICompatibleCustom
        } else {
            this
        }

    private fun normalizeInterfaceLanguage(interfaceLanguage: String): String =
        if (interfaceLanguage.trim().equals("en", ignoreCase = true)) "en" else "ru"

    private fun normalizeRequestTimeoutMillis(requestTimeoutMillis: Long): Long =
        requestTimeoutMillis.takeIf { it >= MIN_REQUEST_TIMEOUT_MILLIS }
            ?: baseSettingsProvider.requestTimeoutMillis.coerceAtLeast(MIN_REQUEST_TIMEOUT_MILLIS)

    private companion object {
        const val MIN_REQUEST_TIMEOUT_MILLIS = 1_000L
        const val DEFAULT_BACKEND_USE_FEW_SHOT_EXAMPLES = true
    }
}
