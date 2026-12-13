@file:OptIn(ExperimentalAtomicApi::class)

package ru.souz.agent.runtime

import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory
import ru.souz.agent.AgentExecutionResult
import ru.souz.agent.GraphStepCallback
import ru.souz.agent.graph.Graph
import ru.souz.agent.state.AgentContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

internal class GraphExecutionDelegate(
    private val logObjectMapper: ObjectMapper,
    loggerClass: Class<*>,
    private val subagentTaskTimeout: Duration = DEFAULT_SUBAGENT_TASK_TIMEOUT,
) {
    private val logger = LoggerFactory.getLogger(loggerClass)
    private val runningJob = AtomicReference<Deferred<*>?>(null)

    fun cancelActiveJob() {
        runningJob.load()?.cancel(CancellationException("Cancelled by facade"))
    }

    suspend fun executeWithTrace(
        graph: Graph<String, String>,
        ctx: AgentContext<String>,
        onStep: GraphStepCallback? = null,
    ): AgentExecutionResult {
        cancelActiveJob()
        val newContext = coroutineScope {
            val result: Deferred<AgentContext<String>> = async {
                withSubagentTasks(subagentTaskTimeout, ctx.runtimeEventSink) { events ->
                    graph.start(ctx.copy(runtimeEventSink = events)) { step, node, from, to ->
                        val fromCtx = from as AgentContext<Any?>
                        val toCtx = to as AgentContext<Any?>
                        val prettyInput = runCatching {
                            logObjectMapper.writeValueAsString(fromCtx.input)
                        }.getOrElse { fromCtx.input.toString() }
                        logger.debug("Step: {}, node: {}, input: {}", step.index, node.name, prettyInput)
                        onStep?.invoke(step, node, fromCtx, toCtx)
                    }
                }
            }
            runningJob.store(result)
            try {
                result.await().copy(runtimeEventSink = ctx.runtimeEventSink)
            } finally {
                runningJob.compareAndSet(result, null)
            }
        }
        return AgentExecutionResult(output = newContext.input, context = newContext)
    }
}
