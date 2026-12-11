package ru.souz.agent.nodes

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import ru.souz.agent.AgentStreamChunk
import ru.souz.agent.DEFAULT_ATTACHMENT_HISTORY_LIMIT
import ru.souz.agent.graph.Node
import ru.souz.agent.runtime.AgentRuntimeEvent
import ru.souz.agent.runtime.AgentRuntimeEventSink
import ru.souz.agent.state.AgentContext
import ru.souz.agent.state.AgentSettings
import ru.souz.agent.spi.AgentSettingsProvider
import ru.souz.agent.spi.prepareInputForModel
import ru.souz.agent.spi.ModelRouting
import ru.souz.agent.spi.RoutedModel
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMResponse
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.toMessage
import kotlin.time.TimeSource
import ru.souz.llms.exceedsContextBudget

/**
 * Nodes with calls to LLM
 */
internal class NodesLLM(
    private val llmApi: LLMChatAPI,
    private val settingsProvider: AgentSettingsProvider,
    private val conversationInstructions: suspend () -> String = { "" },
    private val complexityClassifier: TaskComplexityClassifier? = null,
    /** Rebinds a routed turn's tools to the chosen model: a `SpawnSubagent` child defaults to its parent's model. */
    private val routedTools: ((AgentSettings) -> List<LLMToolSetup>)? = null,
    private val attachmentHistoryLimit: Int = DEFAULT_ATTACHMENT_HISTORY_LIMIT,
) {
    private val l = LoggerFactory.getLogger(NodesLLM::class.java)
    private var initialWaitDecided = false

    private val mutableSideEffects = MutableSharedFlow<AgentStreamChunk>(extraBufferCapacity = 16)
    val sideEffects: Flow<AgentStreamChunk> = mutableSideEffects

    /** SteerableChatNode builds a fresh node for each input revision. Only graph retries reuse its turn. */
    fun chat(name: String = "LLM Chat", streamRevision: Long = 0L): Node<String, LLMResponse.Chat> {
        var previous: Turn? = null
        return Node(name, retryable = true) { ctx ->
            val turn = previous?.takeIf { it.escalated != null } ?: Turn(conversationInstructions(), streamRevision)
            previous = turn
            val escalated = turn.escalated
            val routing = ctx.settings.routing
            when {
                escalated != null -> turn.call(escalated)
                routing != null && complexityClassifier != null -> turn.route(ctx, routing, complexityClassifier)
                else -> {
                    decideInitialWait(ctx, send = true)
                    turn.call(ctx)
                }
            }.also { previous = null }
        }
    }

    private class Turn(val instructions: String, val revision: Long) {
        var compactedHistory: List<LLMRequest.Message>? = null
        var escalated: AgentContext<String>? = null
    }

    private suspend fun Turn.call(ctx: AgentContext<String>, streamRevision: Long? = revision): AgentContext<LLMResponse.Chat> {
        var history = compactedHistory ?: ctx.history
        var request = llmApi.prepareInputForModel(ctx.prepareChatRequest(instructions, history))
        if (compactedHistory == null && request.exceedsContextBudget(ctx.settings.contextSize)) {
            history = llmApi.compactHistory(
                ctx.toChatRequest(history, maxOutputTokens = settingsProvider.summarizationMaxOutputTokens),
                ctx.activeExchangeStartIndex,
                attachmentHistoryLimit,
            )
            compactedHistory = history
            request = llmApi.prepareInputForModel(ctx.prepareChatRequest(instructions, history))
        }
        val response = if (request.exceedsContextBudget(ctx.settings.contextSize)) {
            LLMResponse.Chat.Error(-1, "The conversation, instructions and tools exceed the context budget. " +
                "Shorten the request or increase the configured context size.")
        } else request(ctx, request, streamRevision)
        return ctx.withChatResponse(response, history)
    }

    private fun AgentContext<String>.prepareChatRequest(
        instructions: String,
        history: List<LLMRequest.Message> = this.history,
    ): LLMRequest.Chat =
        toChatRequest(history, maxOutputTokens = CHAT_MAX_OUTPUT_TOKENS)
            .withConversationInstructions(instructions)
            .withFileReferences()

    private fun AgentContext<String>.withChatResponse(
        response: LLMResponse.Chat,
        history: List<LLMRequest.Message> = this.history,
    ): AgentContext<LLMResponse.Chat> =
        map(
            history = history + (response as? LLMResponse.Chat.Ok)?.choices.orEmpty().mapNotNull { it.toMessage() },
            activeExchangeStartIndex = activeExchangeStartIndex + history.size - this.history.size,
        ) { response }

    /**
     * Starts the simple model in parallel when its prepared request fits, holding output until classification
     * and tool-call validation. Only the selected call may compact history. Classifier failure uses the turn's model.
     */
    private suspend fun Turn.route(
        ctx: AgentContext<String>,
        routing: ModelRouting,
        classifier: TaskComplexityClassifier,
    ): AgentContext<LLMResponse.Chat> {
        val normal = ctx.settings.copy(routing = null)
        val simple = ctx.copy(settings = normal.routedTo(routing.simple)).withOnlyTools(emptyList())
        val complex = ctx.on(normal.routedTo(routing.complex))
        val simpleRequest = simple.prepareChatRequest(instructions)
        // A failed speculative call matters only when the simple model is chosen.
        return supervisorScope {
            val speculative = if (simpleRequest.exceedsContextBudget(simple.settings.contextSize)) null else async {
                val input = llmApi.prepareInputForModel(simpleRequest)
                if (input.exceedsContextBudget(simple.settings.contextSize)) null else simple.withChatResponse(request(simple, input))
            }
            val started = TimeSource.Monotonic.markNow()
            val classification = try {
                classifier.classifyTask(ctx.classificationRequest(), ctx.routingCapabilities)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                l.warn("Model routing classifier failed: {}", error.message)
                null
            }
            val (verdict, target) = when (classification?.complex) {
                true -> "complex" to complex
                false -> "simple" to simple
                null -> "unknown" to ctx.on(normal)
            }
            l.info("Model routing class={} model={} waitCategory={} durationMs={}", verdict, target.settings.model,
                classification?.waitCategory, started.elapsedNow().inWholeMilliseconds)
            if (target === simple) {
                val candidate = speculative?.await() ?: call(simple, streamRevision = null)
                val response = candidate.input as? LLMResponse.Chat.Ok
                if (response?.attemptsToolCall() != true) {
                    decideInitialWait(ctx, send = false)
                    val text = response?.finalTextOrNull()
                    if (settingsProvider.useStreaming && !text.isNullOrEmpty()) {
                        ctx.runtimeEventSink.emit(AgentRuntimeEvent.LlmMessageDelta(text))
                        mutableSideEffects.tryEmit(AgentStreamChunk(text, revision))
                    }
                    return@supervisorScope candidate
                }
                escalated = complex
            }
            decideInitialWait(ctx, send = true, classification?.waitCategory)
            speculative?.cancelAndJoin()
            call(escalated ?: target)
        }
    }

    private fun AgentSettings.routedTo(target: RoutedModel): AgentSettings =
        copy(model = target.model, provider = target.provider, routing = null)

    private suspend fun decideInitialWait(ctx: AgentContext<*>, send: Boolean, category: String? = null) {
        if (initialWaitDecided) return
        initialWaitDecided = true
        if (send) ctx.runtimeEventSink.emit(AgentRuntimeEvent.InitialWait(category))
    }

    private fun AgentContext<String>.on(settings: AgentSettings): AgentContext<String> =
        routedTools?.let { copy(settings = settings).withOnlyTools(it(settings)) } ?: copy(settings = settings)

    private fun AgentContext<String>.classificationRequest(): LLMRequest.Chat =
        toChatRequest(
            history.filterNot { it.isInjectedContextMessage() || it.isInjectedMemoryContextMessage() },
            maxOutputTokens = CLASSIFICATION_MAX_OUTPUT_TOKENS,
        ).copy(functions = emptyList())

    /** A call without a stream revision fetches the complete response without emitting deltas. */
    private suspend fun request(
        ctx: AgentContext<*>,
        request: LLMRequest.Chat,
        streamRevision: Long? = null,
    ): LLMResponse.Chat = withContext(Dispatchers.IO) {
        l.debug("LLM input is {}", ctx.input)
        val response = if (streamRevision != null && settingsProvider.useStreaming) {
            streamResponse(request.copy(stream = true), ctx.runtimeEventSink, streamRevision)
        } else llmApi.message(request)
        l.debug("LLM response is {}", response)
        response
    }

    private suspend fun streamResponse(
        request: LLMRequest.Chat,
        eventSink: AgentRuntimeEventSink,
        streamRevision: Long,
    ): LLMResponse.Chat {
        var lastResponse: LLMResponse.Chat = LLMResponse.Chat.Error(-1, "Connection error")
        val choices = sortedMapOf<Int, ChoiceAccumulator>()
        val pending = StringBuilder()
        var chunkSize = 20

        suspend fun publish(content: String) {
            eventSink.emit(AgentRuntimeEvent.LlmMessageDelta(content))
            pending.append(content)
            if (pending.length >= chunkSize) {
                mutableSideEffects.tryEmit(AgentStreamChunk(pending.toString(), streamRevision))
                pending.clear()
                chunkSize *= 3
            }
        }

        llmApi.messageStream(request).takeWhile {
            lastResponse = it
            it is LLMResponse.Chat.Ok
        }.collect { response ->
            response as LLMResponse.Chat.Ok
            val content = response.choices.firstOrNull()?.message?.content.orEmpty()
            if (content.isNotEmpty()) publish(content)
            response.choices.forEach { choice ->
                choices.getOrPut(choice.index) { ChoiceAccumulator(choice.message.role) }.merge(choice)
            }
        }
        if (pending.isNotEmpty()) {
            mutableSideEffects.tryEmit(AgentStreamChunk(pending.toString(), streamRevision))
        }
        return when (val response = lastResponse) {
            is LLMResponse.Chat.Ok -> response.copy(choices = choices.map { (index, acc) -> acc.toChoice(index) })
            else -> response
        }
    }

    private class ChoiceAccumulator(
        var role: LLMMessageRole,
        val content: StringBuilder = StringBuilder(),
        var functionCall: LLMResponse.FunctionCall? = null,
        var functionsStateId: String? = null,
        var finishReason: LLMResponse.FinishReason? = null,
    ) {
        fun merge(choice: LLMResponse.Choice) {
            val msg = choice.message
            content.append(msg.content)
            functionCall = msg.functionCall ?: functionCall
            functionsStateId = msg.functionsStateId ?: functionsStateId
            finishReason = choice.finishReason ?: finishReason
            role = msg.role
        }

        fun toChoice(index: Int): LLMResponse.Choice = LLMResponse.Choice(
            message = LLMResponse.Message(
                content = content.toString(),
                role = role,
                functionCall = functionCall,
                functionsStateId = functionsStateId,
            ),
            index = index,
            finishReason = finishReason,
        )
    }
}

private fun LLMResponse.Chat.Ok.attemptsToolCall(): Boolean = choices.any {
    it.message.functionCall != null || it.finishReason == LLMResponse.FinishReason.function_call ||
        DSML_CALL.containsMatchIn(it.message.content)
}

private val DSML_CALL = Regex("""<[|｜]{1,2}DSML[|｜]{1,2}\s*(?:(?:function_)?calls\s*>|invoke\s+name\s*=)""")
