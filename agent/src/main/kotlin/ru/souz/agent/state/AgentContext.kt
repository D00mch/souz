package ru.souz.agent.state

import ru.souz.agent.runtime.AgentRuntimeEventSink
import ru.souz.agent.spi.ModelRouting
import ru.souz.llms.DEFAULT_MAX_TOKENS
import ru.souz.llms.FileContent
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.LlmProvider
import ru.souz.llms.ToolInvocationMeta
import ru.souz.tool.ToolCategory

data class AgentContext<I>(
    val input: I,
    val settings: AgentSettings,
    val history: List<LLMRequest.Message>,
    val activeTools: List<LLMRequest.Function>,
    val systemPrompt: String,
    val toolInvocationMeta: ToolInvocationMeta = ToolInvocationMeta.localDefault(),
    val runtimeEventSink: AgentRuntimeEventSink = AgentRuntimeEventSink.NONE,
    val inputAttachments: List<FileContent> = emptyList(),
    val replyAttachments: List<FileContent> = emptyList(),
    /** Execution-local boundary; messages from here onward must survive compaction unchanged. */
    val activeExchangeStartIndex: Int = 0,
    /** Execution-local discovery hints, separate from advertised and executable tools. */
    val routingCapabilities: Map<String, String> = emptyMap(),
    /** Owning child task, used to correlate its tool audit within the parent execution. */
    val subagentId: String? = null,
) {
    init {
        require(activeExchangeStartIndex in 0..history.size) { "Active exchange boundary must be within history." }
    }

    /** Replaces advertised and executable tools without inheriting catalog categories. */
    internal fun withOnlyTools(tools: List<LLMToolSetup>): AgentContext<I> {
        val selected = AgentTools(tools)
        return copy(
            settings = settings.copy(tools = selected),
            activeTools = selected.byName.values.map { it.fn },
        )
    }

    inline fun <reified O> map(
        settings: AgentSettings = this.settings,
        history: List<LLMRequest.Message> = this.history,
        activeTools: List<LLMRequest.Function> = this.activeTools,
        systemPrompt: String = this.systemPrompt,
        activeExchangeStartIndex: Int = this.activeExchangeStartIndex,
        routingCapabilities: Map<String, String> = this.routingCapabilities,
        transform: (I) -> O = { it as O },
    ): AgentContext<O> = AgentContext(
        input = transform(input),
        settings = settings,
        history = history,
        activeTools = activeTools,
        systemPrompt = systemPrompt,
        toolInvocationMeta = toolInvocationMeta,
        runtimeEventSink = runtimeEventSink,
        inputAttachments = inputAttachments,
        replyAttachments = replyAttachments,
        activeExchangeStartIndex = activeExchangeStartIndex,
        routingCapabilities = routingCapabilities,
        subagentId = subagentId,
    )
}

data class AgentTools(
    val byCategory: Map<ToolCategory, Map<String, LLMToolSetup>>,
    val byName: Map<String, LLMToolSetup> = byCategory.values.flatMap { it.entries }
        .associate { it.key to it.value },
    val categoryByName: Map<String, ToolCategory> = buildMap {
        byCategory.forEach { (category, name2tool) ->
            name2tool.keys.forEach { name -> put(name, category) }
        }
    }
)

/** Rejects duplicate function names and retains only categories belonging to selected tools. */
fun AgentTools(
    tools: List<LLMToolSetup>,
    categoryByName: Map<String, ToolCategory> = emptyMap(),
): AgentTools {
    val byName = tools.associateBy { it.fn.name }
    require(byName.size == tools.size) { "Selected tool names must be unique." }
    return AgentTools(emptyMap(), byName, categoryByName.filterKeys { it in byName })
}

data class AgentSettings(
    val model: String,
    val provider: LlmProvider,
    val temperature: Float,
    val tools: AgentTools,
    val contextSize: Int = DEFAULT_MAX_TOKENS,
    val reasoningEffort: String? = null,
    /** Pending model routing for the turn's first LLM call; cleared once the model is chosen. */
    val routing: ModelRouting? = null,
) {
    constructor(
        model: String,
        provider: LlmProvider,
        temperature: Float,
        toolsByCategory: Map<ToolCategory, Map<String, LLMToolSetup>>,
        contextSize: Int = DEFAULT_MAX_TOKENS,
        reasoningEffort: String? = null,
    ): this(model, provider, temperature, AgentTools(toolsByCategory), contextSize, reasoningEffort)
}
