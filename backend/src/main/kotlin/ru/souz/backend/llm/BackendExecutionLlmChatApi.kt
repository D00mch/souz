package ru.souz.backend.llm

import java.io.File
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.souz.agent.spi.ChatInputPreparation
import ru.souz.agent.spi.RoutedModel
import ru.souz.backend.app.BackendProviderRetryPolicy
import ru.souz.backend.attachments.AttachmentStorage
import ru.souz.backend.attachments.VoiceAttachmentInput
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.config.NamedLlmConfig
import ru.souz.backend.config.NamedLlmModel
import ru.souz.backend.hooks.HookLlmBudget
import ru.souz.backend.hooks.HookLlmBudget.Companion.withProviderCall
import ru.souz.backend.metrics.BackendMetrics
import ru.souz.backend.metrics.metricOutcome
import ru.souz.backend.metrics.responseMetricOutcome
import ru.souz.db.SettingsProvider
import ru.souz.llms.EmbeddingsModelSelection
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMResponse
import ru.souz.llms.LlmProvider
import ru.souz.llms.ModelResolution
import ru.souz.llms.anthropic.AnthropicChatAPI
import ru.souz.llms.codex.CodexChatAPI
import ru.souz.llms.codex.CodexOAuthService
import ru.souz.llms.exceedsContextBudget
import ru.souz.llms.findLLMModel
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.openai.OpenAICompatibleChatAPI
import ru.souz.llms.resolveChatModel
import ru.souz.llms.resolveEmbeddingsModel
import ru.souz.llms.restJsonMapper
import ru.souz.llms.runtime.VisionGateway
import ru.souz.llms.runtime.supportsImageInput

/** Execution-scoped LLM routing, credentials, retries, and usage over process-owned transports. */
internal class BackendExecutionLlmChatApi(
    private val userId: String,
    private val settingsProvider: SettingsProvider,
    private val credentialResolver: ProviderCredentialResolver,
    private val retryPolicy: BackendProviderRetryPolicy,
    private val httpClients: ProviderHttpClients,
    private val codexOAuthService: CodexOAuthService,
    initialUsage: LLMResponse.Usage = ZERO_USAGE,
    private val delayMillis: suspend (Long) -> Unit = { delay(it) },
    private val providerApiOverride: ((LlmProvider) -> LLMChatAPI?)? = null,
    private val hookBudget: HookLlmBudget? = null,
    private val metrics: BackendMetrics? = null,
    private val llmConfig: NamedLlmConfig = NamedLlmConfig(),
    private val failureMemory: ModelFailureMemory = ModelFailureMemory(),
    private val attachmentStorage: AttachmentStorage? = null,
    private val visionModel: String? = null,
    private val voiceInput: VoiceAttachmentInput? = null,
) : LLMChatAPI, ChatInputPreparation {
    private val providerStateMutex = Mutex()
    private val credentials = mutableMapOf<LlmProvider, ResolvedProviderCredential?>()
    private val providerApis = mutableMapOf<Pair<LlmProvider, NamedLlmModel?>, LLMChatAPI>()

    private val usageMutex = Mutex()
    private var usage = initialUsage

    // Vision has its own model and retries, but shares this execution's credentials, usage and hook budget.
    // Never send its pixels to the main conversation's text-model fallbacks.
    val visionGateway = VisionGateway { input ->
        val route = when {
            visionModel == null -> currentRoute()
            visionModel in llmConfig.selections -> llmConfig.selections.getValue(visionModel).first()
            else -> requireNotNull(findLLMModel(visionModel)).let { RoutedModel(it.alias, it.provider) }
        }
        check(route.provider.supportsImageInput()) { "Image understanding is unavailable for ${route.provider}" }
        val response = message(LLMRequest.Chat(
            model = route.model,
            provider = route.provider,
            contextSize = settingsProvider.contextSize,
            messages = listOf(LLMRequest.Message(
                LLMMessageRole.user, input.question, attachments = input.images.map { it.forVision() },
            )),
        ))
        check(response is LLMResponse.Chat.Ok) { "Image understanding failed" }
        checkNotNull(response.choices.firstOrNull()?.message?.content?.trim()?.takeIf(String::isNotEmpty)) {
            "Image understanding returned no text"
        }
    }

    override suspend fun prepareInput(request: LLMRequest.Chat): LLMRequest.Chat = voiceInput?.prepare(request) ?: request

    override suspend fun message(body: LLMRequest.Chat): LLMResponse.Chat = chat(body, streaming = false).single()

    override suspend fun messageStream(body: LLMRequest.Chat): Flow<LLMResponse.Chat> = chat(body, streaming = true)

    private fun chat(body: LLMRequest.Chat, streaming: Boolean): Flow<LLMResponse.Chat> = flow {
        val summary = settingsProvider.openaiSummarizationModel
        if (body.isSummarization && summary != null) {
            val request = body.copy(model = summary, provider = LlmProvider.OPENAI)
                .withAttachmentImages(userId, attachmentStorage, contextLimit = settingsProvider.contextSize)
            callProvider(LlmProvider.OPENAI, request, summaryApi(), streaming)?.let { emit(it) }
            return@flow
        }
        val stages = chatRoutes(body) { reason ->
            emit(LLMResponse.Chat.Error(-1, "Unsupported backend chat model: $reason."))
            return@flow
        }
        val primary = stages.first()
        val prepared = body.copy(provider = primary.provider).withAttachmentImages(
            userId, attachmentStorage, visionGateway.takeIf { visionModel != null }, settingsProvider.contextSize,
        )
        // Only text (including dedicated vision observations) may move between providers.
        val cascade = stages.size > 1 && prepared.messages.none { !it.attachments.isNullOrEmpty() }
        val candidates = if (cascade) {
            stages.asSequence().filter(failureMemory::shouldTry).ifEmpty { sequenceOf(primary) }
        } else sequenceOf(primary)

        var lastFailure: LLMResponse.Chat.Error? = null
        for (stage in candidates) {
            val named = llmConfig.models[stage.model]
            val request = prepared.copy(
                model = named?.modelId ?: stage.model,
                provider = stage.provider,
                reasoningEffort = body.reasoningEffort ?: llmConfig.reasoningEfforts[stage.model],
            )
            val error = callProvider(stage.provider, request, apiFor(stage.provider, named), streaming)
            val failed = error?.isProviderFailure() == true
            if (cascade) failureMemory.record(stage, failed)
            if (error == null) return@flow
            lastFailure = error
            if (!failed) break
        }
        emit(checkNotNull(lastFailure))
    }

    private suspend fun summaryApi() = providerApiOverride?.invoke(LlmProvider.OPENAI) ?: OpenAICompatibleChatAPI(
        provider = LlmProvider.OPENAI,
        settingsProvider = settingsProvider,
        client = httpClients.openAi,
        apiKey = settingsProvider.openaiSummarizationApiKey ?: credentialFor(LlmProvider.OPENAI),
        baseUrl = settingsProvider.openaiSummarizationBaseUrl,
        requestParameters = settingsProvider.openaiSummarizationParameters,
        timeoutMillis = llmConfig.summarization?.timeoutMillis,
    )

    override suspend fun embeddings(body: LLMRequest.Embeddings): LLMResponse.Embeddings {
        val configuredModel = settingsProvider.embeddingsModel
        val model = when (
            val resolution = resolveEmbeddingsModel(
                rawModel = body.model,
                configuredModel = configuredModel,
                supportedProviders = BackendLlmSupport.embeddingProviders,
            )
        ) {
            is ModelResolution.Resolved -> when (val selection = resolution.value) {
                EmbeddingsModelSelection.Default -> configuredModel
                is EmbeddingsModelSelection.Explicit -> selection.model
            }
            else -> return unsupportedEmbeddingModel(resolution)
        }
        val api = apiFor(model.provider)
        val request = body.copy(model = model.alias)
        return withProviderCall(hookBudget, model.provider) {
            measureAttempt(model.provider, request.model) { outcome ->
                api.embeddings(request).also {
                    outcome(responseMetricOutcome((it as? LLMResponse.Embeddings.Error)?.status))
                }
            }
        }
    }

    override suspend fun uploadFile(file: File): LLMResponse.UploadFile {
        val route = currentRoute()
        val api = apiFor(route)
        return withProviderCall(hookBudget, route.provider) { api.uploadFile(file) }
    }

    override suspend fun downloadFile(fileId: String): String? =
        apiFor(currentRoute()).downloadFile(fileId)

    override suspend fun balance(): LLMResponse.Balance =
        apiFor(currentRoute()).balance()

    suspend fun cumulativeUsage(): LLMResponse.Usage = usageMutex.withLock { usage }

    internal suspend fun credentialFor(provider: LlmProvider): String {
        require(provider in BackendLlmSupport.userManagedKeyProviders) {
            "Provider $provider does not use execution-scoped API-key credentials."
        }
        return providerStateMutex.withLock { resolveCredentialLocked(provider) }.apiKey
    }

    internal fun currentRoute(): RoutedModel {
        val model = settingsProvider.gigaModel
        val id = settingsProvider.executionModelId(model)
        return llmConfig.selections[id]?.first() ?: RoutedModel(id, model.provider)
    }

    private inline fun chatRoutes(body: LLMRequest.Chat, reject: (String) -> Nothing): List<RoutedModel> {
        val provider = body.provider
        if (provider != null && provider !in BackendLlmSupport.chatProviders) reject("provider $provider is unsupported")
        val selection = if (provider == LlmProvider.OPENAI && body.model == LLMModel.OpenAICompatibleCustom.alias) {
            settingsProvider.executionModelId(LLMModel.OpenAICompatibleCustom)
        } else body.model
        llmConfig.selections[selection]?.let { stages ->
            if (provider != null && provider != LlmProvider.OPENAI && provider != stages.first().provider) {
                reject("provider $provider does not match $selection")
            }
            return stages
        }
        if (provider != null) return listOf(RoutedModel(selection, provider))
        val resolved = resolveChatModel(selection, BackendLlmSupport.chatProviders, settingsProvider.gigaModel)
        if (resolved !is ModelResolution.Resolved) reject(resolved.description())
        val id = settingsProvider.executionModelId(resolved.value)
        return llmConfig.selections[id] ?: listOf(RoutedModel(id, resolved.value.provider))
    }

    private suspend fun apiFor(route: RoutedModel) = apiFor(route.provider, llmConfig.models[route.model])

    private suspend fun apiFor(provider: LlmProvider, namedModel: NamedLlmModel? = null): LLMChatAPI {
        if (provider == LlmProvider.GIGA) error(BackendLlmSupport.GIGA_UNSUPPORTED_MESSAGE)
        require(provider in BackendLlmSupport.chatProviders) {
            "Provider $provider is not supported by the backend."
        }
        return providerStateMutex.withLock {
            val cacheKey = provider to namedModel
            providerApis[cacheKey]?.let { return@withLock it }
            val openAi = namedModel as? NamedLlmModel.OpenAI
            val codex = namedModel as? NamedLlmModel.Codex
            val api = providerApiOverride?.invoke(provider) ?: when (provider) {
                LlmProvider.OPENAI,
                LlmProvider.AI_TUNNEL,
                LlmProvider.QWEN,
                -> OpenAICompatibleChatAPI(
                    provider = provider,
                    settingsProvider = settingsProvider,
                    client = when (provider) {
                        LlmProvider.OPENAI -> httpClients.openAi
                        else -> httpClients.standard
                    },
                    apiKey = openAi?.apiKey ?: resolveCredentialLocked(provider).apiKey,
                    baseUrl = openAi?.baseUrl,
                    requestParameters = openAi?.parameters,
                    timeoutMillis = openAi?.timeoutMillis,
                )
                LlmProvider.ANTHROPIC -> AnthropicChatAPI(
                    settingsProvider,
                    httpClients.standard,
                    apiKey = resolveCredentialLocked(provider).apiKey,
                )
                LlmProvider.CODEX -> CodexChatAPI(
                    settingsProvider,
                    codexOAuthService,
                    httpClients.standard,
                    endpoints = codex?.endpoints ?: codexOAuthService.endpoints,
                    serviceTier = codex?.serviceTier,
                    timeoutMillis = codex?.timeoutMillis,
                )
                LlmProvider.GIGA -> error(BackendLlmSupport.GIGA_UNSUPPORTED_MESSAGE)
            }
            providerApis[cacheKey] = api
            api
        }
    }

    private suspend fun resolveCredentialLocked(provider: LlmProvider): ResolvedProviderCredential {
        if (!credentials.containsKey(provider)) credentials[provider] = credentialResolver.resolve(userId, provider)
        return credentials.getValue(provider) ?: error("Missing configured credential for provider $provider.")
    }

    /** Return an unpublished failure to the cascade. After the first emission the stream belongs to this stage. */
    private suspend fun FlowCollector<LLMResponse.Chat>.callProvider(
        provider: LlmProvider,
        body: LLMRequest.Chat,
        api: LLMChatAPI,
        streaming: Boolean,
    ): LLMResponse.Chat.Error? {
        val request = hookBudget?.limitRequest(body) ?: body
        if (request.exceedsContextBudget(settingsProvider.contextSize, includeImageReferences = false)) {
            return LLMResponse.Chat.Error(413, "Prepared input exceeds the configured context budget.")
        }
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            var published = false
            var failure: LLMResponse.Chat.Error? = null
            var previousUsage = ZERO_USAGE
            withProviderCall(hookBudget, provider) {
                measureAttempt(provider, request.model) { outcome ->
                    val responses = if (streaming) api.messageStream(request) else flowOf(api.message(request))
                    responses.takeWhile { response ->
                        if (response is LLMResponse.Chat.Error) {
                            outcome(responseMetricOutcome(response.status))
                            if (!published) failure = response
                        }
                        failure == null
                    }.collect { response ->
                        if (response is LLMResponse.Chat.Ok) {
                            val delta = response.usage.deltaFrom(previousUsage)
                            recordUsage(provider, request.model, delta)
                            previousUsage = previousUsage.plus(delta)
                        }
                        emit(response)
                        published = true
                    }
                }
            }
            if (published) return null
            val error = failure ?: return LLMResponse.Chat.Error(502, "Provider returned an empty stream.")
            if (!shouldRetry(provider, error, attempt)) return error
            delayMillis(backoffForAttempt(attempt++, error.message))
        }
    }

    private suspend fun recordUsage(provider: LlmProvider, model: String, delta: LLMResponse.Usage) {
        usageMutex.withLock { usage = usage.plus(delta) }
        metrics?.llmUsage(provider, model, delta)
        hookBudget?.recordUsage(delta.totalTokens)
    }

    // Accounting must run before cancellation propagates from a provider or collector.
    @Suppress("SuspendFunSwallowedCancellation")
    private suspend fun <T> measureAttempt(
        provider: LlmProvider,
        model: String,
        call: suspend ((String) -> Unit) -> T,
    ): T {
        val started = System.nanoTime()
        var outcome = "success"
        try {
            return call { outcome = it }
        } catch (failure: Throwable) {
            outcome = failure.metricOutcome()
            throw failure
        } finally {
            metrics?.llmAttempt(provider, model, outcome, System.nanoTime() - started)
        }
    }

    private fun shouldRetry(provider: LlmProvider, error: LLMResponse.Chat.Error, attempt: Int): Boolean =
        attempt < retryPolicy.max429Retries && (error.status == TOO_MANY_REQUESTS ||
            (provider == LlmProvider.CODEX && error.status == 503))

    private fun backoffForAttempt(attempt: Int, message: String): Long {
        val retryAfter = RETRY_AFTER.find(message)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (retryAfter != null) return min(retryAfter, retryPolicy.backoffMaxMs)
        return min(retryPolicy.backoffBaseMs * (attempt + 1), retryPolicy.backoffMaxMs)
    }

    private fun unsupportedEmbeddingModel(resolution: ModelResolution<*>): LLMResponse.Embeddings.Error =
        LLMResponse.Embeddings.Error(-1, "Unsupported backend embeddings model: ${resolution.description()}.")

    private companion object {
        const val TOO_MANY_REQUESTS = 429
        val RETRY_AFTER = Regex("""retry-after=(\d+)""", RegexOption.IGNORE_CASE)
        val ZERO_USAGE = LLMResponse.Usage(0, 0, 0, 0)
    }
}

private fun LLMResponse.Chat.Error.isProviderFailure(): Boolean = when (status) {
    400, 404 -> runCatching { restJsonMapper.readTree(message)?.path("error")?.path("code")?.textValue() }.getOrNull() == "model_not_found"
    in 401..403, 408, 429, in 500..599 -> true
    else -> status < 0
}

private fun ModelResolution<*>.description(): String = when (this) {
    is ModelResolution.Resolved -> value.toString()
    is ModelResolution.Unknown -> normalizedInput
    is ModelResolution.Ambiguous -> "$normalizedInput is ambiguous"
    is ModelResolution.UnsupportedProvider -> "provider $provider is unsupported"
}

private fun LLMResponse.Usage.plus(other: LLMResponse.Usage): LLMResponse.Usage =
    LLMResponse.Usage(
        promptTokens = promptTokens + other.promptTokens,
        completionTokens = completionTokens + other.completionTokens,
        totalTokens = totalTokens + other.totalTokens,
        precachedTokens = precachedTokens + other.precachedTokens,
    )

private fun LLMResponse.Usage.deltaFrom(previous: LLMResponse.Usage): LLMResponse.Usage =
    LLMResponse.Usage(
        promptTokens = (promptTokens - previous.promptTokens).coerceAtLeast(0),
        completionTokens = (completionTokens - previous.completionTokens).coerceAtLeast(0),
        totalTokens = (totalTokens - previous.totalTokens).coerceAtLeast(0),
        precachedTokens = (precachedTokens - previous.precachedTokens).coerceAtLeast(0),
    )
