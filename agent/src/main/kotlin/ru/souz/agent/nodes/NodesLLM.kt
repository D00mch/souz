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
    private var escalation: Escalation? = null

    private val mutableSideEffects = MutableSharedFlow<AgentStreamChunk>(extraBufferCapacity = 16)
    val sideEffects: Flow<AgentStreamChunk> = mutableSideEffects

    /**
     * Calls LLM's API with the current [AgentContext.history].
     * Converts [AgentContext.history] into [AgentContext.input] as [LLMRequest.Chat] suitable for LLM call
     *
     * Modifies [AgentContext.history] and [AgentContext.input]
     */
    fun chat(
        name: String = "LLM Chat",
        streamRevision: Long = 0L,
    ): Node<String, LLMResponse.Chat> =
        Node(name, retryable = true) { ctx: AgentContext<String> ->
            // Reuse one personality snapshot if compaction requires rebuilding this call.
            val instructions = conversationInstructions()
            val routing = ctx.settings.routing
            if (routing != null && complexityClassifier != null) {
                route(ctx, routing, complexityClassifier, instructions, streamRevision).also { escalation = null }
            } else {
                decideInitialWait(ctx, send = true)
                call(ctx, instructions, streamRevision)
            }
        }

    /** Calls the LLM on [ctx]'s settings and tools, compacting completed history when the request exceeds the budget. */
    private suspend fun call(
        ctx: AgentContext<String>,
        instructions: String,
        streamRevision: Long,
        bufferedText: StringBuilder? = null,
        attempt: Escalation? = null,
    ): AgentContext<LLMResponse.Chat> {
        val compacted = attempt?.compactedHistory
        var history = compacted ?: ctx.history
        var request = ctx.prepareChatRequest(instructions, history)
        if (compacted == null && request.exceedsContextBudget(ctx.settings.contextSize)) {
            history = llmApi.compactHistory(
                ctx.toChatRequest(history, maxOutputTokens = SUMMARIZATION_MAX_OUTPUT_TOKENS),
                ctx.activeExchangeStartIndex,
                attachmentHistoryLimit,
            )
            attempt?.compactedHistory = history
            request = ctx.prepareChatRequest(instructions, history)
        }
        val response = if (request.exceedsContextBudget(ctx.settings.contextSize)) {
            LLMResponse.Chat.Error(-1, "The conversation, instructions and tools exceed the context budget. " +
                "Shorten the request or increase the configured context size.")
        } else request(ctx, request, streamRevision, bufferedText)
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
    private suspend fun route(
        ctx: AgentContext<String>,
        routing: ModelRouting,
        classifier: TaskComplexityClassifier,
        instructions: String,
        streamRevision: Long,
    ): AgentContext<LLMResponse.Chat> {
        val normal = ctx.settings.copy(routing = null)
        val simple = ctx.copy(settings = normal.routedTo(routing.simple)).withOnlyTools(emptyList())
        val complex = ctx.on(normal.routedTo(routing.complex))
        // Provider retries keep the escalation; a steered input has a new revision.
        val retry = escalation
        if (retry?.revision == streamRevision) return call(complex, instructions, streamRevision, attempt = retry)
        val simpleRequest = simple.prepareChatRequest(instructions)
        // A failed speculative call matters only when the simple model is chosen.
        return supervisorScope {
            val bufferedText = StringBuilder()
            val speculative = if (simpleRequest.exceedsContextBudget(simple.settings.contextSize)) null else async {
                simple.withChatResponse(request(simple, simpleRequest, streamRevision, bufferedText))
            }
            val started = TimeSource.Monotonic.markNow()
            val classification = try {
                classifier.classify(ctx.classificationRequest(), ctx.routingCapabilities)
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
            if (target !== simple) {
                decideInitialWait(ctx, send = true, classification?.waitCategory)
                speculative?.cancelAndJoin()
                return@supervisorScope call(target, instructions, streamRevision)
            }
            val attempt = Escalation(streamRevision)
            val candidate = speculative?.await() ?: call(simple, instructions, streamRevision, bufferedText, attempt)
            val response = candidate.input
            if (response is LLMResponse.Chat.Ok && response.attemptsToolCall()) {
                escalation = attempt
                l.info("Tool call in simple response; escalating to model={}", complex.settings.model)
                decideInitialWait(ctx, send = true, classification?.waitCategory)
                return@supervisorScope call(complex, instructions, streamRevision, attempt = attempt)
            }
            decideInitialWait(ctx, send = false)
            if (response is LLMResponse.Chat.Ok && bufferedText.isNotEmpty()) {
                val text = bufferedText.toString()
                ctx.runtimeEventSink.emit(AgentRuntimeEvent.LlmMessageDelta(text))
                mutableSideEffects.tryEmit(AgentStreamChunk(text, streamRevision))
            }
            candidate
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

    /** Runs one LLM call, collecting speculative text privately when [bufferedText] is supplied. */
    private suspend fun request(
        ctx: AgentContext<*>,
        request: LLMRequest.Chat,
        streamRevision: Long,
        bufferedText: StringBuilder? = null,
    ): LLMResponse.Chat {
        l.debug("LLM input is {}", ctx.input)
        val response = withContext(Dispatchers.IO) {
            if (settingsProvider.useStreaming) {
                streamResponse(
                    request = request.copy(stream = true),
                    eventSink = ctx.runtimeEventSink,
                    streamRevision = streamRevision,
                    bufferedText = bufferedText,
                )
            } else {
                llmApi.message(request)
            }
        }
        l.debug("LLM response is {}", response)
        return response
    }

    private suspend fun streamResponse(
        request: LLMRequest.Chat,
        eventSink: AgentRuntimeEventSink,
        streamRevision: Long,
        bufferedText: StringBuilder?,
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
            if (content.isNotEmpty()) {
                if (bufferedText != null) bufferedText.append(content) else publish(content)
            }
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

    /** Only pre-response history can cross the light/complex boundary or a provider retry. */
    private class Escalation(val revision: Long, var compactedHistory: List<LLMRequest.Message>? = null)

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
