package ru.souz.backend.execution.service

import java.time.Instant
import java.util.UUID
import ru.souz.agent.spi.ModelRouting
import ru.souz.agent.spi.RoutedModel
import ru.souz.agent.spi.AgentToolCatalog
import ru.souz.backend.plugins.BackendPluginRuntime
import ru.souz.backend.plugins.PluginBinding
import ru.souz.backend.agent.model.AgentConversationKey
import ru.souz.backend.agent.model.BackendConversationTurnRequest
import ru.souz.backend.execution.model.AgentExecution
import ru.souz.backend.execution.model.AgentExecutionStatus
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.options.model.Option
import ru.souz.backend.settings.model.EffectiveUserSettings
import ru.souz.backend.settings.service.EffectiveSettingsResolver
import ru.souz.backend.settings.service.UserSettingsOverrides
import ru.souz.llms.findLLMModel
import ru.souz.llms.FileContent
import ru.souz.llms.restJsonMapper
import ru.souz.backend.client.ClientThreadRuntimeRegistry
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.http.invalidV1Request
import ru.souz.backend.http.unsupportedBackendModel

internal data class PreparedChatTurn(
    val normalizedClientMessageId: String?,
    val effectiveSettings: EffectiveUserSettings,
    val execution: AgentExecution,
    val conversationKey: AgentConversationKey,
    val runtimeRequest: BackendConversationTurnRequest,
    val userMessageMetadata: Map<String, String>,
)

internal data class PreparedContinuationTurn(
    val conversationKey: AgentConversationKey,
    val runtimeRequest: BackendConversationTurnRequest,
    val streamingMessagesEnabled: Boolean,
    val toolEventsEnabled: Boolean,
)

internal class AgentExecutionRequestFactory(
    private val effectiveSettingsResolver: EffectiveSettingsResolver,
    private val clientThreadRegistry: ClientThreadRuntimeRegistry? = null,
    private val modelRouting: ModelRouting? = null,
    private val plugins: BackendPluginRuntime? = null,
) {
    suspend fun prepareChatTurn(
        userId: String,
        chatId: UUID,
        content: String,
        clientMessageId: String? = null,
        requestOverrides: UserSettingsOverrides = UserSettingsOverrides(),
        executionId: UUID = UUID.randomUUID(),
        latestDeviceContextJson: String = "{}",
        userMessageMetadataExtras: Map<String, String> = emptyMap(),
        clientToolsEnabled: Boolean = false,
        trustedInteractive: Boolean = false,
        attachments: List<FileContent> = emptyList(),
    ): PreparedChatTurn {
        // Client-Souz identity is caller-supplied and cannot authorize owner-scoped plugin services.
        val pluginSnapshot = if (clientToolsEnabled) null else plugins?.snapshotForRequest()
        val available = effectiveSettingsResolver.advertisedToolNames(pluginSnapshot?.catalog ?: AgentToolCatalog())
        val effectiveSettings = effectiveSettingsResolver.resolve(userId, requestOverrides, availableToolNames = available)
        val pluginBindings = pluginSnapshot?.defaultBindings.orEmpty().filter { binding ->
            pluginSnapshot?.catalog?.toolsByCategory?.values?.any { tools ->
                tools.keys.any { it.startsWith("plugin.${binding.id}.") && it in effectiveSettings.enabledTools }
            } == true
        }
        val provider = effectiveSettingsResolver.namedModels.selections[effectiveSettings.defaultModel]?.first()?.provider
            ?: requireNotNull(findLLMModel(effectiveSettings.defaultModel)).provider
        if (provider !in BackendLlmSupport.chatProviders) {
            throw unsupportedBackendModel()
        }
        val normalizedClientMessageId = clientMessageId?.trim()?.takeIf { it.isNotEmpty() }
        val routing = modelRouting?.takeIf { requestOverrides.defaultModel == null }?.let { configured ->
            if (!effectiveSettings.hasSavedDefaultModel || effectiveSettings.defaultModel == effectiveSettingsResolver.defaultModel()) {
                configured
            } else {
                configured.copy(complex = RoutedModel(effectiveSettings.defaultModel, provider))
            }
        }?.takeIf { targets ->
            listOf(targets.simple, targets.complex).all { effectiveSettingsResolver.isSelectableDefaultModel(userId, it.model) }
        }
        val memoryMutationAllowed = trustedInteractive && !clientToolsEnabled
        // Turning intermediate messages off also drops the narration prompt instruction.
        val narrateSteps = effectiveSettings.narrateSteps && effectiveSettings.intermediateMessages
        val execution = AgentExecution(
            id = executionId,
            userId = userId,
            chatId = chatId,
            userMessageId = null,
            assistantMessageId = null,
            status = AgentExecutionStatus.QUEUED,
            requestId = null,
            clientMessageId = normalizedClientMessageId,
            model = effectiveSettings.defaultModel,
            provider = provider,
            startedAt = Instant.now(),
            finishedAt = null,
            cancelRequested = false,
            errorCode = null,
            errorMessage = null,
            usage = null,
            metadata = executionMetadata(
                reasoningEffort = effectiveSettings.reasoningEffort,
                temperature = effectiveSettings.temperature,
                locale = effectiveSettings.locale.toLanguageTag(),
                timeZone = effectiveSettings.timeZone.id,
                systemPrompt = effectiveSettings.systemPrompt,
                streamingMessages = effectiveSettings.streamingMessages,
                narrateSteps = narrateSteps,
                intermediateMessages = effectiveSettings.intermediateMessages,
                showToolEvents = effectiveSettings.showToolEvents,
                requestTimeoutMillis = effectiveSettings.requestTimeoutMillis,
                useFewShotExamples = effectiveSettings.useFewShotExamples,
                enabledTools = effectiveSettings.enabledTools,
            ) + mapOf(
                METADATA_MEMORY_MUTATION_ALLOWED to memoryMutationAllowed.toString(),
                METADATA_PLUGIN_BINDINGS to restJsonMapper.writeValueAsString(pluginBindings),
            ),
            latestDeviceContextJson = latestDeviceContextJson,
            runtimeOwner = clientThreadRegistry?.runtimeOwner?.takeIf { clientToolsEnabled },
            runtimeLeaseUntil = ClientThreadRuntimeRegistry.leaseUntil().takeIf { clientToolsEnabled },
        )

        return PreparedChatTurn(
            normalizedClientMessageId = normalizedClientMessageId,
            effectiveSettings = effectiveSettings,
            execution = execution,
            conversationKey = AgentConversationKey.fromChat(userId, chatId),
            runtimeRequest = BackendConversationTurnRequest(
                reasoningEffort = effectiveSettings.reasoningEffort,
                prompt = content,
                attachments = attachments,
                model = effectiveSettings.defaultModel,
                locale = effectiveSettings.locale.toLanguageTag(),
                timeZone = effectiveSettings.timeZone.id,
                executionId = execution.id.toString(),
                temperature = effectiveSettings.temperature,
                systemPrompt = effectiveSettings.systemPrompt,
                streamingMessages = effectiveSettings.streamingMessages,
                narrateSteps = narrateSteps,
                requestTimeoutMillis = effectiveSettings.requestTimeoutMillis,
                useFewShotExamples = effectiveSettings.useFewShotExamples,
                enabledTools = effectiveSettings.enabledTools.toSet(),
                pluginBindings = pluginBindings,
                clientToolsEnabled = clientToolsEnabled,
                memoryMutationAllowed = memoryMutationAllowed,
                routing = routing,
            ),
            userMessageMetadata = userMessageMetadata(normalizedClientMessageId) + userMessageMetadataExtras,
        )
    }

    fun prepareContinuationTurn(
        execution: AgentExecution,
        option: Option,
    ): PreparedContinuationTurn {
        val runtimeRequest = createContinuationTurnRequest(execution, option)
        return PreparedContinuationTurn(
            conversationKey = AgentConversationKey.fromChat(execution.userId, execution.chatId),
            runtimeRequest = runtimeRequest,
            streamingMessagesEnabled = runtimeRequest.streamingMessages == true,
            toolEventsEnabled = executionMetadataBoolean(execution, METADATA_SHOW_TOOL_EVENTS) ?: false,
        )
    }

    fun createContinuationTurnRequest(
        execution: AgentExecution,
        option: Option,
    ): BackendConversationTurnRequest {
        val model = execution.model ?: throw internalError("Execution model is missing.")
        val builtin = findLLMModel(model)
        if (builtin == null && model !in effectiveSettingsResolver.namedModelNames) {
            throw invalidV1Request("Unknown configured model: $model.")
        }
        if (builtin != null && builtin !in BackendLlmSupport.chatModels) {
            throw unsupportedBackendModel()
        }
        return BackendConversationTurnRequest(
            prompt = option.toContinuationInput(),
            reasoningEffort = execution.metadata[METADATA_REASONING_EFFORT],
            model = model,
            locale = execution.metadata[METADATA_LOCALE]
                ?: throw internalError("Execution locale is missing."),
            timeZone = execution.metadata[METADATA_TIME_ZONE]
                ?: throw internalError("Execution timeZone is missing."),
            executionId = execution.id.toString(),
            temperature = executionMetadataFloat(execution, METADATA_TEMPERATURE),
            systemPrompt = execution.metadata[METADATA_SYSTEM_PROMPT]?.takeIf { it.isNotEmpty() },
            streamingMessages = executionMetadataBoolean(execution, METADATA_STREAMING_MESSAGES),
            narrateSteps = executionMetadataBoolean(execution, METADATA_NARRATE_STEPS) ?: false,
            requestTimeoutMillis = executionMetadataLong(execution, METADATA_REQUEST_TIMEOUT_MILLIS),
            useFewShotExamples = executionMetadataBoolean(execution, METADATA_USE_FEW_SHOT_EXAMPLES),
            enabledTools = executionMetadataStringSet(execution, METADATA_ENABLED_TOOLS),
            memoryMutationAllowed = executionMetadataBoolean(execution, METADATA_MEMORY_MUTATION_ALLOWED) == true,
            pluginBindings = execution.metadata[METADATA_PLUGIN_BINDINGS]?.let {
                restJsonMapper.readValue(it, Array<PluginBinding>::class.java).toList()
            }.orEmpty(),
        )
    }

    private fun userMessageMetadata(clientMessageId: String?): Map<String, String> =
        clientMessageId?.let { linkedMapOf("clientMessageId" to it) } ?: emptyMap()

    private fun executionMetadata(
        reasoningEffort: String?,
        temperature: Float,
        locale: String,
        timeZone: String,
        systemPrompt: String?,
        streamingMessages: Boolean,
        narrateSteps: Boolean,
        intermediateMessages: Boolean,
        showToolEvents: Boolean,
        requestTimeoutMillis: Long,
        useFewShotExamples: Boolean,
        enabledTools: Set<String>,
    ): Map<String, String> = buildMap {
        put(METADATA_TEMPERATURE, temperature.toString())
        put(METADATA_LOCALE, locale)
        put(METADATA_TIME_ZONE, timeZone)
        put(METADATA_STREAMING_MESSAGES, streamingMessages.toString())
        put(METADATA_NARRATE_STEPS, narrateSteps.toString())
        put(METADATA_INTERMEDIATE_MESSAGES, intermediateMessages.toString())
        put(METADATA_SHOW_TOOL_EVENTS, showToolEvents.toString())
        put(METADATA_REQUEST_TIMEOUT_MILLIS, requestTimeoutMillis.toString())
        put(METADATA_USE_FEW_SHOT_EXAMPLES, useFewShotExamples.toString())
        put(METADATA_ENABLED_TOOLS, restJsonMapper.writeValueAsString(enabledTools.sorted()))
        systemPrompt?.let { put(METADATA_SYSTEM_PROMPT, it) }
        reasoningEffort?.let { put(METADATA_REASONING_EFFORT, it) }
    }

    private fun executionMetadataFloat(
        execution: AgentExecution,
        key: String,
    ): Float? = execution.metadata[key]?.toFloatOrNull()

    private fun executionMetadataLong(
        execution: AgentExecution,
        key: String,
    ): Long? = execution.metadata[key]?.toLongOrNull()

    private fun executionMetadataBoolean(
        execution: AgentExecution,
        key: String,
    ): Boolean? = execution.metadata[key]?.toBooleanStrictOrNull()

    private fun executionMetadataStringSet(
        execution: AgentExecution,
        key: String,
    ): Set<String>? {
        val raw = execution.metadata[key] ?: return null
        return runCatching {
            restJsonMapper.readValue(raw, Array<String>::class.java).toSet()
        }.getOrElse {
            throw internalError("Execution $key metadata is invalid.")
        }
    }
}

private const val METADATA_PLUGIN_BINDINGS = "pluginBindings"

private fun Option.toContinuationInput(): String {
    val answer = answer ?: error("Option answer is required for continuation.")
    val optionById = options.associateBy { it.id }
    val selectedOptions = answer.selectedOptionIds.mapNotNull(optionById::get).map { option ->
        linkedMapOf(
            "id" to option.id,
            "label" to option.label,
            "content" to option.content,
        )
    }
    val payload = linkedMapOf<String, Any?>(
        "type" to "option_answer",
        "optionId" to id.toString(),
        "kind" to kind.value,
        "selectionMode" to selectionMode,
        "selectedOptionIds" to answer.selectedOptionIds.toList(),
        "selectedOptions" to selectedOptions,
        "freeText" to answer.freeText,
        "metadata" to answer.metadata,
    )
    return "$OPTION_CONTINUATION_PREFIX ${restJsonMapper.writeValueAsString(payload)}"
}

private fun internalError(message: String): BackendV1Exception =
    BackendV1Exception(
        status = io.ktor.http.HttpStatusCode.InternalServerError,
        code = "internal_error",
        message = message,
    )

private const val METADATA_REASONING_EFFORT = "reasoningEffort"
private const val METADATA_TEMPERATURE = "temperature"
private const val METADATA_LOCALE = "locale"
private const val METADATA_TIME_ZONE = "timeZone"
private const val METADATA_SYSTEM_PROMPT = "systemPrompt"
internal const val METADATA_NARRATE_STEPS = "narrateSteps"
internal const val METADATA_INTERMEDIATE_MESSAGES = "intermediateMessages"
/** Marks a scheduled-task execution: it runs in a hidden chat, so it never waits for an option answer. */
internal const val METADATA_SCHEDULED_TASK = "scheduledTask"
private const val METADATA_STREAMING_MESSAGES = "streamingMessages"
private const val METADATA_SHOW_TOOL_EVENTS = "showToolEvents"
private const val METADATA_REQUEST_TIMEOUT_MILLIS = "requestTimeoutMillis"
private const val METADATA_USE_FEW_SHOT_EXAMPLES = "useFewShotExamples"
private const val METADATA_ENABLED_TOOLS = "enabledTools"
private const val METADATA_MEMORY_MUTATION_ALLOWED = "memoryMutationAllowed"
private const val OPTION_CONTINUATION_PREFIX = "__option_answer__"
