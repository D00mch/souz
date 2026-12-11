package ru.souz.backend.llm

import java.io.File
import kotlin.math.min
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import ru.souz.agent.spi.ChatInputPreparation
import ru.souz.backend.app.BackendProviderRetryPolicy
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.hooks.HookLlmBudget
import ru.souz.backend.llm.quota.ExecutionQuotaManager
import ru.souz.backend.metrics.BackendMetrics
import ru.souz.backend.metrics.metricOutcome
import ru.souz.backend.metrics.responseMetricOutcome
import ru.souz.backend.config.NamedLlmConfig
import ru.souz.backend.config.NamedLlmModel
import ru.souz.db.SettingsProvider
import ru.souz.llms.EmbeddingsModelSelection
import ru.souz.llms.AI_TUNNEL_MAX_ATTEMPTS
import ru.souz.llms.retryRequest
import ru.souz.llms.retryChatStream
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
import ru.souz.llms.local.LocalChatAPI
import ru.souz.llms.openai.OpenAICompatibleChatAPI
import ru.souz.backend.attachments.AttachmentStorage
import ru.souz.backend.attachments.VoiceAttachmentInput
import ru.souz.llms.exceedsContextBudget
import ru.souz.llms.imageFileReferences
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.local.withLocalVisionImages
import ru.souz.llms.runtime.VisionGateway
import ru.souz.llms.runtime.supportsImageInput

/** Execution-scoped LLM routing, credentials, retries, and usage over process-owned transports. */
internal class BackendExecutionLlmChatApi(
    private val userId: String,
    private val executionQuotas: ExecutionQuotaManager,
    private val settingsProvider: SettingsProvider,
    private val credentialResolver: ProviderCredentialResolver,
    private val retryPolicy: BackendProviderRetryPolicy,
    private val httpClients: ProviderHttpClients,
    private val localChatApi: LocalChatAPI,
    private val codexOAuthService: CodexOAuthService,
    initialUsage: LLMResponse.Usage = ZERO_USAGE,
    private val delayMillis: suspend (Long) -> Unit = { delay(it) },
    private val providerApiOverride: ((LlmProvider) -> LLMChatAPI)? = null,
    private val hookBudget: HookLlmBudget? = null,
    private val metrics: BackendMetrics? = null,
    private val llmConfig: NamedLlmConfig = NamedLlmConfig(),
    private val fallbackModels: List<String> = emptyList(),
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
        val model = if (visionModel == null) settingsProvider.gigaModel else findLLMModel(visionModel)
        val provider = model?.provider ?: LlmProvider.OPENAI
        check(provider.supportsImageInput() || provider == LlmProvider.LOCAL) { "Image understanding is unavailable for $provider" }
        suspend fun analyze(attachments: List<String>): String {
            val request = LLMRequest.Chat(
                model = if (visionModel == null) settingsProvider.executionModelId(requireNotNull(model)) else model?.alias ?: visionModel,
                provider = provider,
                contextSize = settingsProvider.contextSize,
                messages = listOf(LLMRequest.Message(
                    LLMMessageRole.user, input.question, attachments = attachments,
                )),
            )
            val response = when (val route = chatRoute(request)) {
                is ChatRoute.Ready -> {
                    val api = apiFor(route.provider, route.namedModel)
                    callProvider(route.provider, route.request, api)
                }
                is ChatRoute.Rejected -> route.error
            }
            check(response is LLMResponse.Chat.Ok) { "Image understanding failed" }
            return checkNotNull(response.choices.firstOrNull()?.message?.content?.trim()?.takeIf(String::isNotEmpty)) {
                "Image understanding returned no text"
            }
        }
        if (provider == LlmProvider.LOCAL) withLocalVisionImages(input.images, ::analyze)
        else analyze(input.images.map { it.forVision() })
    }

    private suspend fun prepareVision(route: ChatRoute.Ready): ChatRoute.Ready =
        if (visionModel == null) route else route.copy(
            request = route.request.withAttachmentImages(userId, attachmentStorage, visionGateway, settingsProvider.contextSize),
        )

    override suspend fun prepareInput(request: LLMRequest.Chat): LLMRequest.Chat = voiceInput?.prepare(request) ?: request

    override suspend fun message(body: LLMRequest.Chat): LLMResponse.Chat =
        withImageProjection(body) { messageWithImages(body) }

    private suspend fun <T> withImageProjection(body: LLMRequest.Chat, call: suspend () -> T): T =
        if (attachmentStorage == null || body.imageFileReferences().isEmpty()) call()
        else executionQuotas.withImageProjectionPermit(call)

    private suspend fun messageWithImages(body: LLMRequest.Chat): LLMResponse.Chat {
        val summarizationModel = settingsProvider.openaiSummarizationModel
        if (body.isSummarization && summarizationModel != null) {
            val api = providerApiOverride?.invoke(LlmProvider.OPENAI) ?: OpenAICompatibleChatAPI(
                provider = LlmProvider.OPENAI,
                settingsProvider = settingsProvider,
                client = httpClients.openAi,
                apiKey = settingsProvider.openaiSummarizationApiKey ?: credentialFor(LlmProvider.OPENAI),
                baseUrl = settingsProvider.openaiSummarizationBaseUrl,
                requestParameters = settingsProvider.openaiSummarizationParameters,
            )
            val request = prepareImages(body.copy(model = summarizationModel, provider = LlmProvider.OPENAI)).let {
                if (llmConfig.summarization == null) it.withDefaultReasoningEffort() else it
            }
            return callProvider(LlmProvider.OPENAI, request, api)
        }
        val primary = when (val route = chatRoute(body)) {
            is ChatRoute.Ready -> prepareVision(route)
            is ChatRoute.Rejected -> return route.error
        }
        val prepared = body.copy(messages = primary.request.messages)
        val fallbacks = fallbackModels.map { chatRoute(prepared.copy(model = it, provider = findLLMModel(it)?.provider ?: LlmProvider.OPENAI)) }
            .filterIsInstance<ChatRoute.Ready>()
        val routes = (listOf(primary) + fallbacks).distinctBy { it.target }
        if (routes.size == 1) return chat(primary)
        var lastFailure: LLMResponse.Chat.Error? = null
        for (route in routes) {
            val failureKey = route.target to userId.takeIf { usesUserKey(route) }
            if (!failureMemory.shouldTry(failureKey)) continue
            val response = chat(route).let { result ->
                if (result is LLMResponse.Chat.Error && lastFailure?.retryable == false) result.copy(retryable = false) else result
            }
            val failed = response is LLMResponse.Chat.Error && response.isProviderFailure()
            failureMemory.record(failureKey, failed)
            if (!failed) return response
            log.warn("Model {} failed with status {}; trying the next fallback model", route.request.model, response.status)
            lastFailure = response
        }
        // Every model is cooling down: the requested one is still the best attempt.
        return lastFailure ?: chat(primary)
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

    override suspend fun messageStream(body: LLMRequest.Chat): Flow<LLMResponse.Chat> = flow {
        withImageProjection(body) {
            val (provider, request, namedModel) = when (val route = chatRoute(body)) {
                is ChatRoute.Ready -> prepareVision(route)
                is ChatRoute.Rejected -> {
                    emit(route.error)
                    return@withImageProjection
                }
            }
            val prepared = prepareImages(request)
            val api = apiFor(provider, namedModel)
            retryingStream(provider, api, prepared).collect { emit(it) }
        }
    }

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
        return retryRequest(
            attempts = if (model.provider == LlmProvider.AI_TUNNEL) AI_TUNNEL_MAX_ATTEMPTS else 1,
            shouldRetry = { it is LLMResponse.Embeddings.Error },
            delayBeforeRetry = { attempt, _ -> delayMillis(250L * (attempt + 1)) },
        ) {
            withProviderCall(model.provider) {
                measureAttempt(model.provider, request.model) { outcome ->
                    api.embeddings(request).also {
                        outcome(responseMetricOutcome((it as? LLMResponse.Embeddings.Error)?.status))
                    }
                }
            }
        }
    }

    override suspend fun uploadFile(file: File): LLMResponse.UploadFile {
        val provider = currentProvider()
        val api = apiFor(provider, currentNamedModel())
        return withProviderCall(provider) { api.uploadFile(file) }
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

    private fun currentProvider(): LlmProvider = settingsProvider.gigaModel.provider

    private fun currentNamedModel(): NamedLlmModel? = llmConfig.models[
        settingsProvider.executionModelId(settingsProvider.gigaModel)
    ]

    private fun chatRoute(request: LLMRequest.Chat): ChatRoute {
        val body = if (request.provider == LlmProvider.OPENAI && request.model == LLMModel.OpenAICompatibleCustom.alias) {
            request.copy(model = settingsProvider.executionModelId(LLMModel.OpenAICompatibleCustom))
        } else request
        if (body.provider == null || body.provider == LlmProvider.OPENAI) {
            llmConfig.models[body.model]?.let { model ->
                return ChatRoute.Ready(LlmProvider.OPENAI, body.copy(model = model.modelId, provider = LlmProvider.OPENAI), model)
            }
        }
        body.provider?.let { provider ->
            return if (provider in BackendLlmSupport.chatProviders) ChatRoute.Ready(provider, body.withDefaultReasoningEffort())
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

    private fun LLMRequest.Chat.withDefaultReasoningEffort(): LLMRequest.Chat = copy(
        reasoningEffort = reasoningEffort ?: findLLMModel(model)?.takeIf { it.provider == provider }
            ?.let { llmConfig.reasoningEfforts[it.alias] },
    )

    private suspend fun apiFor(provider: LlmProvider, namedModel: NamedLlmModel? = null): LLMChatAPI {
        if (provider == LlmProvider.GIGA) error(BackendLlmSupport.GIGA_UNSUPPORTED_MESSAGE)
        require(provider in BackendLlmSupport.chatProviders) {
            "Provider $provider is not supported by the backend."
        }
        if (provider == LlmProvider.LOCAL && providerApiOverride == null) return localChatApi
        return providerStateMutex.withLock {
            val cacheKey = provider to namedModel
            providerApis[cacheKey]?.let { return@withLock it }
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
                    apiKey = namedModel?.apiKey ?: resolveCredentialLocked(provider).apiKey,
                    baseUrl = namedModel?.baseUrl,
                    requestParameters = namedModel?.parameters,
                    maxAttempts = 1, // The execution wrapper budgets and measures every retry.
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
                )
                LlmProvider.LOCAL -> localChatApi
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

    private fun attempts(provider: LlmProvider): Int =
        if (provider == LlmProvider.AI_TUNNEL) AI_TUNNEL_MAX_ATTEMPTS else retryPolicy.max429Retries + 1

    private fun shouldRetry(provider: LlmProvider, error: LLMResponse.Chat.Error): Boolean =
        error.retryable && (provider == LlmProvider.AI_TUNNEL || error.status == TOO_MANY_REQUESTS ||
            (provider == LlmProvider.CODEX && error.status == 503))

    private suspend fun retryDelay(provider: LlmProvider, attempt: Int, error: LLMResponse.Chat.Error) =
        delayMillis(if (provider == LlmProvider.AI_TUNNEL) 250L * (attempt + 1) else backoffForAttempt(attempt, error.message))

    private fun terminalResponse(provider: LlmProvider, response: LLMResponse.Chat): LLMResponse.Chat =
        if (provider == LlmProvider.AI_TUNNEL && response is LLMResponse.Chat.Error) response.copy(retryable = false) else response

    private suspend fun retryChat(provider: LlmProvider, request: suspend () -> LLMResponse.Chat): LLMResponse.Chat =
        terminalResponse(provider, retryRequest(
            attempts(provider),
            shouldRetry = { it is LLMResponse.Chat.Error && shouldRetry(provider, it) },
            delayBeforeRetry = { attempt, error -> retryDelay(provider, attempt, error as LLMResponse.Chat.Error) },
            request = request,
        ))

    private suspend fun callProvider(provider: LlmProvider, body: LLMRequest.Chat, api: LLMChatAPI): LLMResponse.Chat {
        val request = hookBudget?.limitRequest(body) ?: body
        if (request.exceedsContextBudget(settingsProvider.contextSize, includeImageReferences = false)) return contextBudgetError()
        return retryChat(provider) {
            withProviderCall(provider) {
                measureAttempt(provider, request.model) { outcome ->
                    api.message(request).also { response ->
                        outcome(responseMetricOutcome((response as? LLMResponse.Chat.Error)?.status))
                        if (response is LLMResponse.Chat.Ok) recordUsage(provider, request.model, response.usage)
                    }
                }
            }
        }
    }

    private fun contextBudgetError() = LLMResponse.Chat.Error(-1, "Prepared input exceeds the configured context budget.")

    private fun retryingStream(provider: LlmProvider, api: LLMChatAPI, body: LLMRequest.Chat): Flow<LLMResponse.Chat> = flow {
        val request = hookBudget?.limitRequest(body) ?: body
        if (request.exceedsContextBudget(settingsProvider.contextSize, includeImageReferences = false)) {
            emit(contextBudgetError())
            return@flow
        }
        retryChatStream(
            attempts(provider),
            shouldRetry = { shouldRetry(provider, it) },
            delayBeforeRetry = { attempt, error -> retryDelay(provider, attempt, error) },
        ) {
            flow {
                var previousUsage = ZERO_USAGE
                withProviderCall(provider) {
                    measureAttempt(provider, request.model) { outcome ->
                        api.messageStream(request).collect { response ->
                            if (response is LLMResponse.Chat.Error) outcome(responseMetricOutcome(response.status))
                            if (response is LLMResponse.Chat.Ok) {
                                val delta = response.usage.deltaFrom(previousUsage)
                                recordUsage(provider, request.model, delta)
                                previousUsage = previousUsage.plus(delta)
                            }
                            emit(response)
                        }
                    }
                }
            }
        }.map { terminalResponse(provider, it) }.collect { emit(it) }
    }

    private suspend fun recordUsage(provider: LlmProvider, model: String, delta: LLMResponse.Usage) {
        usageMutex.withLock { usage = usage.plus(delta) }
        metrics?.llmUsage(provider, model, delta)
        executionQuotas.recordTokenUsage(userId, delta.totalTokens)
        hookBudget?.recordUsage(delta.totalTokens)
    }

    // Shared by parents, children and LLM-backed tools, including every retry.
    internal suspend fun <T> withProviderCall(provider: LlmProvider, call: suspend () -> T): T =
        executionQuotas.withExecutionPermit(userId) {
            executionQuotas.withProviderPermit(provider) {
                executionQuotas.checkRequestRate(userId)
                executionQuotas.checkTokenQuota(userId)
                hookBudget?.reserveCall()
                call()
            }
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
        status == 429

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
