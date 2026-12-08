package ru.souz.agent.nodes

import org.slf4j.LoggerFactory
import ru.souz.agent.graph.Node
import ru.souz.agent.runtime.AgentToolExecutor
import ru.souz.agent.state.AgentContext
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMResponse
import ru.souz.llms.toSystemPromptMessage

internal object NodesPlain {
    fun inputToHistory(name: String = "Input->History"): Node<String, String> = Node(name) { ctx ->
        val history = ctx.history.ifEmpty { listOf(ctx.systemPrompt.toSystemPromptMessage()) } +
            LLMRequest.Message(LLMMessageRole.user, ctx.input, files = ctx.inputAttachments)
        ctx.map(history = history, activeExchangeStartIndex = history.lastIndex) { it }
    }

    fun responseToString(
        name: String = "Response -> String",
    ): Node<LLMResponse.Chat.Ok, String> = Node(name) { ctx ->
        val content = ctx.input.finalTextOrNull()
            ?: run {
                LoggerFactory.getLogger(NodesPlain::class.java).warn(
                    "LLM returned no choices; using empty response. model={}, created={}",
                    ctx.input.model,
                    ctx.input.created,
                )
                ""
            }
        ctx.map { content }
    }

    fun toolUse(
        executor: AgentToolExecutor,
        name: String = "toolUse",
    ): Node<LLMResponse.Chat.Ok, String> = Node(name) { ctx ->
        val selection = ctx.replyAttachments.applyReplyFileSelection(executeFunctionCalls(ctx, executor).map { it.message })
        ctx.map(history = ctx.history + selection.messages) { ctx.history.last().content }
            .copy(replyAttachments = selection.files)
    }

    suspend fun executeFunctionCalls(
        ctx: AgentContext<LLMResponse.Chat.Ok>,
        executor: AgentToolExecutor,
    ): List<ExecutedToolCall> = ctx.input.choices.mapNotNull { choice ->
        val message = choice.message
        val functionCall = message.functionCall
        val functionsStateId = message.functionsStateId
        if (functionCall != null && functionsStateId != null) {
            ExecutedToolCall(
                functionCall = functionCall,
                message = executor.execute(
                    settings = ctx.settings,
                    functionCall = functionCall,
                    meta = ctx.toolInvocationMeta,
                    toolCallId = functionsStateId,
                    eventSink = ctx.runtimeEventSink,
                ).copy(functionsStateId = functionsStateId),
            )
        } else null
    }

    data class ExecutedToolCall(
        val functionCall: LLMResponse.FunctionCall,
        val message: LLMRequest.Message,
    )
}

internal fun LLMResponse.Chat.Ok.finalTextOrNull(): String? =
    choices.lastOrNull { it.message.content.isNotBlank() }?.message?.content ?: choices.lastOrNull()?.message?.content
