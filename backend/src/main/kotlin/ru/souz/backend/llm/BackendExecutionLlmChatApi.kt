package ru.souz.backend.llm

import java.io.File
import kotlin.math.min
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import ru.souz.agent.spi.ChatInputPreparation
import ru.souz.backend.app.BackendProviderRetryPolicy
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.hooks.HookLlmBudget
import ru.souz.backend.hooks.HookLlmBudget.Companion.withProviderCall
import ru.souz.backend.metrics.BackendMetrics
import ru.souz.backend.metrics.metricOutcome
import ru.souz.backend.metrics.responseMetricOutcome
import ru.souz.backend.config.NamedLlmConfig
import ru.souz.backend.config.NamedLlmModel
import ru.souz.db.SettingsProvider
import ru.souz.llms.EmbeddingsModelSelection
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMResponse
import ru.souz.llms.LlmProvider
import ru.souz.llms.ModelResolution
import ru.souz.llms.anthropic.AnthropicChatAPI
import ru.souz.llms.codex.CodexChatAPI
import ru.souz.llms.codex.CodexOAuthService
import ru.souz.llms.findLLMModel
import ru.souz.llms.resolveChatModel
import ru.souz.llms.resolveEmbeddingsModel
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.openai.OpenAICompatibleChatAPI
import ru.souz.backend.attachments.AttachmentStorage
import ru.souz.backend.attachments.VoiceAttachmentInput
import ru.souz.llms.exceedsContextBudget
import ru.souz.llms.LLMMessageRole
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
        val selection = visionModel ?: currentSelection()
        val primary = llmConfig.cascades[selection]?.first()
        val request = LLMRequest.Chat(
            model = primary ?: selection,
            provider = if (visionModel == null && primary == null) settingsProvider.gigaModel.provider else null,
            contextSize = settingsProvider.contextSize,
            messages = listOf(LLMRequest.Message(
                LLMMessageRole.user, input.question, attachments = input.images.map { it.forVision() },
            )),
        )
        val response = when (val route = chatRoute(request)) {
            is ChatRoute.Ready -> {
                check(route.provider.supportsImageInput()) { "Image understanding is unavailable for ${route.provider}" }
                val api = apiFor(route.provider, route.namedModel)
                callProvider(route.provider, route.request, api)
            }
            is ChatRoute.Rejected -> route.error
        }
        check(response is LLMResponse.Chat.Ok) { "Image understanding failed" }
        checkNotNull(response.choices.firstOrNull()?.message?.content?.trim()?.takeIf(String::isNotEmpty)) {
            "Image understanding returned no text"
        }
    }

    private suspend fun prepareVision(route: ChatRoute.Ready): ChatRoute.Ready =
        if (visionModel == null) route else route.copy(
            request = route.request.withAttachmentImages(userId, attachmentStorage, visionGateway, settingsProvider.contextSize),
        )

    override suspend fun prepareInput(request: LLMRequest.Chat): LLMRequest.Chat = voiceInput?.prepare(request) ?: request

    override suspend fun message(body: LLMRequest.Chat): LLMResponse.Chat {
        val summarizationModel = settingsProvider.openaiSummarizationModel
        if (body.isSummarization && summarizationModel != null) {
            val api = providerApiOverride?.invoke(LlmProvider.OPENAI) ?: OpenAICompatibleChatAPI(
                provider = LlmProvider.OPENAI,
                settingsProvider = settingsFor(llmConfig.summarization),
                client = httpClients.openAi,
                apiKey = settingsProvider.openaiSummarizationApiKey ?: credentialFor(LlmProvider.OPENAI),
                baseUrl = settingsProvider.openaiSummarizationBaseUrl,
                requestParameters = settingsProvider.openaiSummarizationParameters,
            )
            val request = prepareImages(body.copy(model = summarizationModel, provider = LlmProvider.OPENAI))
            return callProvider(LlmProvider.OPENAI, request, api)
        }
        return cascade(body, streaming = false).single()
    }

    override suspend fun messageStream(body: LLMRequest.Chat): Flow<LLMResponse.Chat> = cascade(body, streaming = true)

    private fun cascade(input: LLMRequest.Chat, streaming: Boolean): Flow<LLMResponse.Chat> = flow {
        val body = if (input.provider == LlmProvider.OPENAI && input.model == LLMModel.OpenAICompatibleCustom.alias) {
            input.copy(model = settingsProvider.executionModelId(LLMModel.OpenAICompatibleCustom))
        } else input
        val targets = llmConfig.cascades[body.model]
        val routes = (targets ?: listOf(body.model)).map { name ->
            val request = if (targets == null) body else body.copy(model = name, provider = null)
            when (val route = chatRoute(request)) {
                is ChatRoute.Ready -> route
                is ChatRoute.Rejected -> {
                    emit(route.error)
                    return@flow
                }
            }
        }
        val messages = prepareVision(routes.first()).request.messages
        fun attempt(route: ChatRoute.Ready): Flow<LLMResponse.Chat> = flow {
            val prepared = route.copy(request = route.request.copy(messages = messages))
            if (streaming) {
                val api = apiFor(route.provider, route.namedModel)
                emitAll(retryingStream(route.provider, api, prepared.request))
            } else emit(chat(prepared))
        }
        if (routes.size == 1) {
            emitAll(attempt(routes.first()))
            return@flow
        }
        var lastFailure: LLMResponse.Chat.Error? = null
        for (route in routes) {
            val key = route.target to userId.takeIf { usesUserKey(route) }
            if (!failureMemory.shouldTry(key)) continue
            var published = false
            var failure: LLMResponse.Chat.Error? = null
            attempt(route).takeWhile { response ->
                failure = (response as? LLMResponse.Chat.Error)?.takeIf { it.isProviderFailure() }
                published || failure == null
            }.collect {
                emit(it)
                published = true
            }
            failureMemory.record(key, failure != null)
            if (published || failure == null) return@flow
            log.warn("Model {} failed with status {} in cascade {}", route.request.model, failure?.status, body.model)
            lastFailure = failure
        }
        // If all stages are cooling down, try the primary once.
        if (lastFailure != null) emit(lastFailure) else emitAll(attempt(routes.first()))
    }

    private suspend fun chat(route: ChatRoute.Ready): LLMResponse.Chat {
        val request = prepareImages(route.request)
        val api = apiFor(route.provider, route.namedModel)
        return callProvider(route.provider, request, api)
    }

    private suspend fun prepareImages(body: LLMRequest.Chat): LLMRequest.Chat =
        if (visionModel == null || body.isSummarization) body.withAttachmentImages(
            userId, attachmentStorage, contextLimit = settingsProvider.contextSize,
        ) else body

    // A user's own key fails for that user only; every other credential is shared by the whole server.
    private suspend fun usesUserKey(route: ChatRoute.Ready): Boolean =
        route.namedModel == null && route.provider in BackendLlmSupport.userManagedKeyProviders &&
            providerStateMutex.withLock { resolveCredentialLocked(route.provider) }.source == CredentialSource.USER_MANAGED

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
        val provider = currentProvider()
        val api = apiFor(provider, currentNamedModel())
        return withProviderCall(hookBudget, provider) { api.uploadFile(file) }
    }

    override suspend fun downloadFile(fileId: String): String? =
        apiFor(currentProvider(), currentNamedModel()).downloadFile(fileId)

    override suspend fun balance(): LLMResponse.Balance =
        apiFor(currentProvider(), currentNamedModel()).balance()

    suspend fun cumulativeUsage(): LLMResponse.Usage = usageMutex.withLock { usage }

    internal suspend fun credentialFor(provider: LlmProvider): String {
        require(provider in BackendLlmSupport.userManagedKeyProviders) {
            "Provider $provider does not use execution-scoped API-key credentials."
        }
        return providerStateMutex.withLock { resolveCredentialLocked(provider) }.apiKey
    }

    private fun currentSelection() = settingsProvider.executionModelId(settingsProvider.gigaModel)
    private fun currentProvider() = llmConfig.providerForSelection(currentSelection())
    private fun currentNamedModel(): NamedLlmModel? {
        val selection = currentSelection()
        return llmConfig.models[llmConfig.cascades[selection]?.first() ?: selection]
    }

    private fun chatRoute(body: LLMRequest.Chat): ChatRoute {
        llmConfig.models[body.model]?.let { model ->
            if (body.provider == null || body.provider == LlmProvider.OPENAI || body.provider == model.provider) {
                return ChatRoute.Ready(model.provider, body.copy(model = model.modelId, provider = model.provider,
                    reasoningEffort = body.reasoningEffort ?: llmConfig.reasoningEfforts[body.model]), model)
            }
        }
        body.provider?.let { provider ->
            val effort = body.reasoningEffort ?: findLLMModel(body.model)?.takeIf { it.provider == provider }
                ?.let { llmConfig.reasoningEfforts[it.alias] }
            return if (provider in BackendLlmSupport.chatProviders) ChatRoute.Ready(provider, body.copy(reasoningEffort = effort))
            else rejectChatRoute(ModelResolution.UnsupportedProvider(body, provider))
        }
        return when (val resolution = resolveChatModel(
            rawModel = body.model,
            supportedProviders = BackendLlmSupport.chatProviders,
            preferredModel = settingsProvider.gigaModel,
        )) {
            is ModelResolution.Resolved -> chatRoute(
                body.copy(model = settingsProvider.executionModelId(resolution.value), provider = resolution.value.provider),
            )
            else -> rejectChatRoute(resolution)
        }
    }

    private fun settingsFor(model: NamedLlmModel?): SettingsProvider =
        model?.timeoutMillis?.let { timeout ->
            object : SettingsProvider by settingsProvider { override var requestTimeoutMillis = timeout }
        } ?: settingsProvider

    private suspend fun apiFor(provider: LlmProvider, namedModel: NamedLlmModel? = null): LLMChatAPI {
        if (provider == LlmProvider.GIGA) error(BackendLlmSupport.GIGA_UNSUPPORTED_MESSAGE)
        require(provider in BackendLlmSupport.chatProviders) {
            "Provider $provider is not supported by the backend."
        }
        return providerStateMutex.withLock {
            val cacheKey = provider to namedModel
            providerApis[cacheKey]?.let { return@withLock it }
            val requestSettings = settingsFor(namedModel)
            val api = providerApiOverride?.invoke(provider) ?: when (provider) {
                LlmProvider.OPENAI,
                LlmProvider.AI_TUNNEL,
                LlmProvider.QWEN,
                -> OpenAICompatibleChatAPI(
                    provider = provider,
                    settingsProvider = requestSettings,
                    client = when (provider) {
                        LlmProvider.OPENAI -> httpClients.openAi
                        else -> httpClients.standard
                    },
                    apiKey = namedModel?.apiKey ?: resolveCredentialLocked(provider).apiKey,
                    baseUrl = namedModel?.baseUrl,
                    requestParameters = namedModel?.parameters,
                )
                LlmProvider.ANTHROPIC -> AnthropicChatAPI(
                    requestSettings,
                    httpClients.standard,
                    apiKey = resolveCredentialLocked(provider).apiKey,
                )
                LlmProvider.CODEX -> CodexChatAPI(
                    requestSettings,
                    codexOAuthService,
                    httpClients.standard,
                    namedModel?.endpoints ?: codexOAuthService.endpoints,
                    namedModel?.serviceTier,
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

    private suspend fun callProvider(provider: LlmProvider, body: LLMRequest.Chat, api: LLMChatAPI): LLMResponse.Chat {
        val request = hookBudget?.limitRequest(body) ?: body
        if (request.exceedsContextBudget(settingsProvider.contextSize, includeImageReferences = false)) return contextBudgetError()
        var attempt = 0
        while (true) {
            val response = withProviderCall(hookBudget, provider) {
                measureAttempt(provider, request.model) { outcome ->
                    api.message(request).also { response ->
                        outcome(responseMetricOutcome((response as? LLMResponse.Chat.Error)?.status))
                        if (response is LLMResponse.Chat.Ok) recordUsage(provider, request.model, response.usage)
                    }
                }
            }
            if (response !is LLMResponse.Chat.Error || !shouldRetry(provider, response, attempt)) return response
            delayMillis(backoffForAttempt(attempt, response.message))
            attempt += 1
        }
    }

    private fun contextBudgetError() = LLMResponse.Chat.Error(413, "Prepared input exceeds the configured context budget.")

    private fun retryingStream(provider: LlmProvider, api: LLMChatAPI, body: LLMRequest.Chat): Flow<LLMResponse.Chat> = flow {
        val prepared = prepareImages(body)
        val request = hookBudget?.limitRequest(prepared) ?: prepared
        if (request.exceedsContextBudget(settingsProvider.contextSize, includeImageReferences = false)) {
            emit(contextBudgetError())
            return@flow
        }
        var attempt = 0
        while (true) {
            try {
                var emitted = false
                var previousUsage = ZERO_USAGE
                withProviderCall(hookBudget, provider) {
                    measureAttempt(provider, request.model) { outcome ->
                        api.messageStream(request).collect { response ->
                            if (response is LLMResponse.Chat.Error) outcome(responseMetricOutcome(response.status))
                            if (!emitted && response is LLMResponse.Chat.Error && shouldRetry(provider, response, attempt)) {
                                throw RetryStream(response)
                            }
                            if (response is LLMResponse.Chat.Ok) {
                                val delta = response.usage.deltaFrom(previousUsage)
                                recordUsage(provider, request.model, delta)
                                previousUsage = previousUsage.plus(delta)
                            }
                            emit(response)
                            emitted = true
                        }
                    }
                }
                return@flow
            } catch (retry: RetryStream) {
                delayMillis(backoffForAttempt(attempt, retry.error.message))
                attempt += 1
            }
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

    private fun rejectChatRoute(resolution: ModelResolution<*>): ChatRoute.Rejected =
        ChatRoute.Rejected(LLMResponse.Chat.Error(-1, "Unsupported backend chat model: ${resolution.description()}."))

    private fun unsupportedEmbeddingModel(resolution: ModelResolution<*>): LLMResponse.Embeddings.Error =
        LLMResponse.Embeddings.Error(-1, "Unsupported backend embeddings model: ${resolution.description()}.")

    private companion object {
        const val TOO_MANY_REQUESTS = 429
        val RETRY_AFTER = Regex("""retry-after=(\d+)""", RegexOption.IGNORE_CASE)
        val ZERO_USAGE = LLMResponse.Usage(0, 0, 0, 0)
        val log: Logger = LoggerFactory.getLogger(BackendExecutionLlmChatApi::class.java)
    }
}

private sealed interface ChatRoute {
    data class Ready(val provider: LlmProvider, val request: LLMRequest.Chat, val namedModel: NamedLlmModel? = null) : ChatRoute {
        /** The upstream model and connection this route reaches; named connections are shared, process-wide instances. */
        val target = Triple(provider, namedModel, request.model)
    }
    data class Rejected(val error: LLMResponse.Chat.Error) : ChatRoute
}

/** The provider failed rather than the request: no HTTP status, 5xx, rejected credentials, timeout or rate limit. */
private fun LLMResponse.Chat.Error.isProviderFailure(): Boolean =
    status !in 400..499 ||
        status in 401..403 ||
        status == 408 ||
        status == 429 ||
        ((status == 400 || status == 404) && runCatching {
            ru.souz.llms.restJsonMapper.readTree(message)?.path("error")?.path("code")?.asText()
        }.getOrNull() == "model_not_found")

private class RetryStream(val error: LLMResponse.Chat.Error) : Exception("retry", null, false, false)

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
