package ru.souz.agent

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import ru.souz.ToolLoopGraphBasedAgent
import ru.souz.agent.runtime.AgentRuntimeEvent
import ru.souz.agent.runtime.AgentRuntimeEventSink
import ru.souz.agent.runtime.withSubagentTasks
import ru.souz.agent.runtime.AgentToolExecutor
import ru.souz.agent.spi.AgentSettingsProvider
import ru.souz.agent.spi.AgentTelemetry
import ru.souz.agent.state.AgentContext
import ru.souz.agent.state.AgentSettings
import ru.souz.agent.state.AgentTools
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMException
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.LlmProvider
import ru.souz.llms.LLMResponse
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.restJsonMapper
import ru.souz.tool.ToolCategory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import ru.souz.llms.FileContent
import ru.souz.llms.FilePresentation

class SubagentToolTest {
    @Test
    fun `reasoning effort reaches streaming and ordinary child requests`() = runTest {
        for (streaming in listOf(false, true)) {
            val requests = mutableListOf<LLMRequest.Chat>()
            val subagent = subagent(streaming = streaming, prepare = { input, _ ->
                setup(settings().copy(reasoningEffort = input.reasoningEffort))
            }) { request -> requests += request; response("done") }
            val efforts = listOf(null, "minimal", "low", "medium", "high")
            assertEquals(efforts.filterNotNull(), subagent.fn.parameters.properties.getValue("reasoningEffort").enum)
            for (effort in efforts) assertEquals("done", subagent.call(reasoningEffort = effort)["result"].asText())
            assertEquals(efforts, requests.map { it.reasoningEffort })
        }
    }

    @Test
    fun `each tool invocation starts with only its task and selected tools`() = runTest {
        val requests = mutableListOf<LLMRequest.Chat>()
        val selected = tool("Selected")
        val parentSettings = settings()
        val subagent = subagent(prepare = { input, _ ->
            setup(parentSettings, if (input.task == "first") listOf(selected) else emptyList())
        }) { request -> requests += request; response("done") }

        assertEquals("done", subagent.call("first")["result"].asText())
        assertEquals("done", subagent.call("second")["result"].asText())

        assertEquals(listOf("child instructions", "first"), requests[0].messages.map { it.content })
        assertEquals(listOf("child instructions", "second"), requests[1].messages.map { it.content })
        assertEquals(listOf("Selected"), requests[0].functions.map { it.name })
        assertTrue(requests[1].functions.isEmpty())
        requests.forEach {
            assertEquals(parentSettings.model, it.model)
            assertEquals(parentSettings.temperature, it.temperature)
            assertEquals(parentSettings.contextSize, it.contextSize)
            assertEquals(ru.souz.agent.nodes.CHAT_MAX_OUTPUT_TOKENS, it.maxTokens)
        }
        assertEquals(listOf("ParentTool"), parentSettings.tools.byName.keys.toList())
    }

    @Test
    fun `fabricated call cannot reach an unselected tool in parent settings`() = runTest {
        var forbiddenCalls = 0
        var requests = 0
        val forbidden = tool("Forbidden") { forbiddenCalls += 1; "secret" }
        val subagent = subagent(prepare = { _, _ -> setup(settings(forbidden)) }) { request ->
            assertTrue(request.functions.isEmpty())
            if (++requests == 1) response(toolName = "Forbidden") else {
                assertContains(request.messages.last().content, "no such function Forbidden")
                response("denied")
            }
        }

        assertEquals("denied", subagent.call()["result"].asText())
        assertEquals(0, forbiddenCalls)
    }

    @Test
    fun `streaming child tools preserve metadata and report each call once to the parent`() = runTest {
        val meta = ToolInvocationMeta(
            userId = "user", conversationId = "conversation", requestId = "request",
            locale = "en", timeZone = "Europe/Moscow",
            attributes = mapOf("clientSessionId" to "client-session", "connectionId" to "connection"),
        )
        var toolCalls = 0
        val file = FileContent("image-id", "image.png", "image/png", 100, FilePresentation.image)
        val delegate = tool("Selected") { assertSame(meta, it); toolCalls += 1; "tool result" }
        val selected = object : LLMToolSetup by delegate {
            override suspend fun invoke(functionCall: LLMResponse.FunctionCall, meta: ToolInvocationMeta) =
                delegate.invoke(functionCall, meta).copy(files = listOf(file), replyFiles = listOf(file))
        }
        var requests = 0
        val categories = mutableListOf<String?>()
        val subagent = subagent(
            streaming = true,
            telemetry = AgentTelemetry { categories += it.toolCategory },
            prepare = { _, actualMeta ->
                assertSame(meta, actualMeta)
                setup(settings(selected), listOf(selected))
            },
        ) { request ->
            assertTrue(request.stream == true)
            if (++requests <= 2) response("Inspect $requests.", "Selected") else {
                val result = request.messages.last()
                assertEquals(LLMMessageRole.function, result.role)
                assertEquals("tool result", result.content)
                assertEquals("Selected", result.name)
                assertEquals("call-1", result.functionsStateId)
                assertEquals(listOf(file), result.files)
                response("child answer")
            }
        }

        val events = mutableListOf<AgentRuntimeEvent>()
        val result = subagent.call(meta = meta, eventSink = AgentRuntimeEventSink { events += it })
        assertEquals("child answer", result["result"].asText())
        assertEquals(file.fileId, result["files"].single()["fileId"].asText())
        assertEquals(2, toolCalls)
        assertEquals<List<String?>>(List(2) { ToolCategory.FILES.name }, categories)
        // Both model turns used "call-1". Each invocation needs a distinct, paired audit ID.
        val ids = events.filterIsInstance<AgentRuntimeEvent.ToolCallStarted>().map { it.toolCallId }
        assertEquals(2, ids.size)
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(ids, events.filterIsInstance<AgentRuntimeEvent.ToolCallFinished>().map { it.toolCallId })
        assertEquals(listOf("Inspect 1.", "Inspect 2."), events.filterIsInstance<AgentRuntimeEvent.AssistantMessage>().map { it.content })
        assertTrue(events.none { it is AgentRuntimeEvent.InitialWait || it is AgentRuntimeEvent.LlmMessageDelta })
    }

    @Test
    fun `turn budget accepts a last-turn answer or stops before another model call`() = runTest {
        for (limit in listOf(1, 2, 32, 128)) for (finish in listOf(false, true)) {
            var requests = 0
            var toolCalls = 0
            val selected = tool("Selected") { toolCalls += 1; "result" }
            val subagent = subagent(tools = listOf(selected)) {
                if (++requests == limit && finish) response("done") else response(toolName = "Selected")
            }
            val result = subagent.call(maxTurns = limit.takeUnless { it == 32 })
            assertEquals(limit, requests)
            assertEquals(if (finish) limit - 1 else limit, toolCalls)
            if (finish) {
                assertEquals("done", result["result"].asText())
                continue
            }
            val error = result["error"]
            assertEquals("subagent_turn_limit", error["code"].asText())
            assertContains(error["message"].asText(), "$limit model turns")
            assertContains(error["message"].asText(), "side effects")
            assertEquals("failed", result["status"].asText())
            assertFalse(result.has("result"))
            val progress = result["progress"]
            assertEquals(limit, progress["modelTurns"].asInt())
            assertTrue(progress["sideEffectsMayHaveOccurred"].asBoolean())
            assertEquals(limit, progress["completedToolCallCount"].asInt())
            assertEquals(limit.coerceAtMost(8), progress["completedToolCalls"].size())
            assertEquals((limit - 8).coerceAtLeast(0), progress["omittedToolCallCount"].asInt())
        }
    }

    @Test
    fun `last turn reports every returned tool result including errors and preserves completed work`() = runTest {
        val writes = mutableListOf<String>()
        val selected = listOf(
            tool("WriteFile") { writes += "report.md"; "Wrote report.md" },
            tool("CheckFile") { """{"error":"validation failed"}""" },
        )
        val subagent = subagent(tools = selected) {
            response().copy(choices = selected.mapIndexed { index, tool ->
                val choice = response("private child text", tool.fn.name).choices.single()
                choice.copy(index = index, message = choice.message.copy(functionsStateId = "call-$index"))
            })
        }

        val result = subagent.call(maxTurns = 1)
        val calls = result["progress"]["completedToolCalls"]
        assertEquals(listOf("report.md"), writes)
        assertEquals(listOf("WriteFile", "CheckFile"), calls.map { it["name"].asText() })
        assertEquals(listOf("call-0", "call-1"), calls.map { it["toolCallId"].asText() })
        assertEquals(listOf("Wrote report.md", """{"error":"validation failed"}"""), calls.map { it["result"].asText() })
        assertTrue(calls.none { it["truncated"].asBoolean() })
        assertFalse(result.toString().contains("private child text"))
    }

    @Test
    fun `exhaustion reports are bounded and warn even without tool results`() = runTest {
        for (count in listOf(0, 10)) {
            val large = "x".repeat(2048)
            val results = List(count) { index ->
                LLMRequest.Message(LLMMessageRole.function, "$index:$large",
                    functionsStateId = "id".repeat(200), name = "Tool".repeat(100), attachments = listOf("private attachment"))
            }
            val implementation = mockk<Agent>()
            coEvery { implementation.execute(any(), any(), any()) } throws AgentTurnLimitException(1, results)
            val result = SubagentTool({ implementation }) { _, _ -> setup() }.call(maxTurns = 1)
            val progress = result["progress"]
            val calls = progress["completedToolCalls"]
            assertEquals("failed", result["status"].asText())
            assertTrue(progress["sideEffectsMayHaveOccurred"].asBoolean())
            assertEquals(count, progress["completedToolCallCount"].asInt())
            assertEquals(if (count == 0) 0 else 2, progress["omittedToolCallCount"].asInt())
            assertEquals(if (count == 0) emptyList() else (2..9).map(Int::toString),
                calls.map { it["result"].asText().substringBefore(':') })
            calls.forEach {
                assertEquals("Tool".repeat(64), it["name"].asText())
                assertEquals("id".repeat(128), it["toolCallId"].asText())
                assertEquals(1024, it["result"].asText().length)
                assertTrue(it["truncated"].asBoolean())
            }
            assertFalse(result.toString().contains("private attachment"))
            assertTrue(result.toString().length < 15_000)
        }
    }

    @Test
    fun `exhaustion reports only this execution's tool results when an agent is reused`() = runTest {
        var calls = 0
        val selected = tool("Selected") { "result ${++calls}" }
        val agent = agent(maxTurns = 1) { response(toolName = "Selected") }
        val context = AgentContext(
            "task", settings(selected),
            listOf(LLMRequest.Message(LLMMessageRole.function, "previous execution", name = "OtherTool")),
            listOf(selected.fn), "instructions",
        )
        repeat(2) { index ->
            val error = assertFailsWith<AgentTurnLimitException> { agent.execute(context) }
            assertEquals(listOf("result ${index + 1}"), error.toolResults.map { it.content })
        }
    }

    @Test
    fun `invalid inputs fail before preparation and duplicate tool names fail before calling provider`() = runTest {
        var preparations = 0
        val subagent = subagent(prepare = { _, _ ->
            preparations += 1
            setup(tools = listOf(tool("Duplicate"), tool("Duplicate")))
        }) {
            error("Provider must not be called")
        }
        val invalidInputs = listOf(emptyMap(), mapOf("task" to " "), mapOf("task" to "Task", "skillIds" to 2)) +
            listOf(-1, 0, 129).map { mapOf("task" to "Task", "maxTurns" to it) } +
            listOf("", "unknown").map { mapOf("task" to "Task", "reasoningEffort" to it) }
        for (arguments in invalidInputs) {
            val response = subagent.invoke(LLMResponse.FunctionCall(subagent.fn.name, arguments))
            assertEquals("invalid_subagent_input", restJsonMapper.readTree(response.content)["error"]["code"].asText())
        }
        assertEquals(0, preparations)
        assertContains(subagent.call()["error"]["message"].asText(), "tool names must be unique")
    }

    @Test
    fun `provider error becomes a structured tool failure`() = runTest {
        val subagent = subagent { LLMResponse.Chat.Error(503, "provider unavailable") }
        val failure = subagent.call()["error"]
        assertEquals("subagent_failed", failure["code"].asText())
        assertContains(failure["message"].asText(), "503")
        assertContains(failure["message"].asText(), "provider unavailable")
    }

    @Test
    fun `failed child tool returns a failure without graph retries`() = runTest {
        var toolCalls = 0
        val selected = tool("Selected") { toolCalls += 1; throw LLMException(LLMResponse.Chat.Error(500, "failed tool")) }
        val subagent = subagent(tools = listOf(selected)) { response(toolName = "Selected") }
        assertEquals("subagent_failed", subagent.call()["error"]["code"].asText())
        assertEquals(1, toolCalls)
    }

    @Test
    fun `parent cancellation cancels an active model or tool`() = runTest {
        for (duringTool in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val waitForCancellation: suspend () -> Nothing = {
                started.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
            val selected = tool("Selected") { waitForCancellation() }
            val subagent = subagent(tools = listOf(selected)) {
                if (duringTool) response(toolName = "Selected") else waitForCancellation()
            }
            val execution = async { subagent.call() }
            started.await()
            execution.cancelAndJoin()
            assertTrue(stopped.isCompleted)
            assertFailsWith<CancellationException> { execution.await() }
        }
    }

    @Test
    fun `agent cancellation or replacement stops execution and resets the turn budget`() = runTest {
        for (replace in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val agent = agent(maxTurns = 1) { request ->
                if (request.messages.last().content == "wait") {
                    started.complete(Unit)
                    awaitCancellation()
                }
                response("done")
            }
            val context = AgentContext("wait", settings(), emptyList(), emptyList(), "instructions")
            val execution = async { agent.execute(context) }
            started.await()

            if (!replace) {
                agent.cancelActiveJob()
                execution.join()
            }
            assertEquals("done", agent.execute(context.copy(input = "next")).output)
            assertFailsWith<CancellationException> { execution.await() }
        }
    }

    @Test
    fun `child cancellation immediately before returning cannot publish a successful result`() = runTest {
        val implementation = mockk<Agent>()
        coEvery { implementation.execute(any(), any(), any()) } coAnswers {
            currentCoroutineContext().cancel()
            AgentExecutionResult("discarded", firstArg())
        }
        val subagent = SubagentTool({ implementation }) { _, _ -> setup() }
        assertEquals("cancelled", subagent.call()["status"].asText())
    }

    @Test
    fun `concurrent child graphs keep histories tools and streams separate`() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val subagent = subagent(streaming = true, prepare = { input, _ ->
            setup(tools = listOf(tool(input.task)))
        }) { request ->
            val task = request.messages.last().content
            assertEquals(listOf("child instructions", task), request.messages.map { it.content })
            assertEquals(listOf(task), request.functions.map { it.name })
            if (task == "first") { firstStarted.complete(Unit); releaseFirst.await() }
            response(task)
        }
        withContext(Dispatchers.Default) { withSubagentTasks {
            suspend fun invoke(name: String, args: Map<String, Any>) = restJsonMapper.readTree(subagent.tools
                .single { it.fn.name == name }.invoke(LLMResponse.FunctionCall(name, args)).content)
            val first = invoke(SubagentTool.NAME, mapOf("task" to "first"))["subagentId"].asText()
            firstStarted.await()
            val second = invoke(SubagentTool.NAME, mapOf("task" to "second"))["subagentId"].asText()
            assertEquals("second", invoke(SubagentTool.WAIT, mapOf("subagentId" to second))["result"].asText())
            assertEquals("running", invoke(SubagentTool.WAIT, mapOf("subagentId" to first, "timeoutMs" to 0))["status"].asText())
            releaseFirst.complete(Unit)
            assertEquals("first", invoke(SubagentTool.WAIT, mapOf("subagentId" to first))["result"].asText())
        } }
    }

    private fun subagent(
        streaming: Boolean = false,
        telemetry: AgentTelemetry = AgentTelemetry.NONE,
        tools: List<LLMToolSetup> = emptyList(),
        prepare: suspend (SubagentTool.Input, ToolInvocationMeta) -> SubagentTool.Setup = { _, _ -> setup(tools = tools) },
        respond: suspend (LLMRequest.Chat) -> LLMResponse.Chat,
    ): SubagentTool = SubagentTool({ maxTurns -> agent(streaming, telemetry, maxTurns, respond) }, prepare = prepare)

    private fun agent(
        streaming: Boolean = false,
        telemetry: AgentTelemetry = AgentTelemetry.NONE,
        maxTurns: Int = 32,
        respond: suspend (LLMRequest.Chat) -> LLMResponse.Chat,
    ): Agent {
        val api = mockk<LLMChatAPI>()
        coEvery { api.message(any()) } coAnswers { respond(firstArg()) }
        coEvery { api.messageStream(any()) } coAnswers {
            val request = firstArg<LLMRequest.Chat>()
            flow { emit(respond(request)) }
        }
        val settings = mockk<AgentSettingsProvider> {
            every { useStreaming } returns streaming
            every { subagentTaskTimeout } returns ru.souz.agent.runtime.DEFAULT_SUBAGENT_TASK_TIMEOUT
        }
        return ToolLoopGraphBasedAgent(api, settings, maxTurns, telemetry)
    }

    private suspend fun SubagentTool.call(
        task: String = "task", maxTurns: Int? = null, meta: ToolInvocationMeta = ToolInvocationMeta.localDefault(),
        reasoningEffort: String? = null, eventSink: AgentRuntimeEventSink = AgentRuntimeEventSink.NONE,
    ) = withContext(Dispatchers.Default) { withSubagentTasks(eventSink = eventSink) {
        val spawned = restJsonMapper.readTree(invoke(LLMResponse.FunctionCall(fn.name, buildMap {
        put("task", task)
        maxTurns?.let { put("maxTurns", it) }
        reasoningEffort?.let { put("reasoningEffort", it) }
        }), meta).content)
        if (!spawned.has("subagentId")) spawned else restJsonMapper.readTree(tools
            .single { it.fn.name == SubagentTool.WAIT }.invoke(LLMResponse.FunctionCall(SubagentTool.WAIT,
                mapOf("subagentId" to spawned["subagentId"].asText(), "timeoutMs" to 30000))).content)
    } }

    private fun setup(settings: AgentSettings = settings(), tools: List<LLMToolSetup> = emptyList()) =
        SubagentTool.Setup(settings.copy(tools = AgentTools(tools, settings.tools.categoryByName)), "child instructions")

    private fun settings(parentTool: LLMToolSetup = tool("ParentTool")) = AgentSettings(
        model = "child-model",
        provider = LlmProvider.OPENAI,
        temperature = 0.3f,
        contextSize = 16_000,
        toolsByCategory = mapOf(ToolCategory.FILES to mapOf(parentTool.fn.name to parentTool)),
    )

    private fun tool(
        name: String,
        execute: suspend (ToolInvocationMeta) -> String = { "{}" },
    ): LLMToolSetup = object : LLMToolSetup {
        override val fn = LLMRequest.Function(name, name, LLMRequest.Parameters("object", emptyMap()))

        override suspend fun invoke(functionCall: LLMResponse.FunctionCall) =
            invoke(functionCall, ToolInvocationMeta.localDefault())

        override suspend fun invoke(functionCall: LLMResponse.FunctionCall, meta: ToolInvocationMeta) =
            LLMRequest.Message(LLMMessageRole.function, execute(meta), name = name)
    }

    private fun response(content: String = "", toolName: String? = null) = LLMResponse.Chat.Ok(
        choices = listOf(LLMResponse.Choice(
            message = LLMResponse.Message(
                content, LLMMessageRole.assistant,
                functionCall = toolName?.let { LLMResponse.FunctionCall(it, emptyMap()) },
                functionsStateId = toolName?.let { "call-1" },
            ),
            index = 0,
            finishReason = if (toolName == null) LLMResponse.FinishReason.stop else LLMResponse.FinishReason.function_call,
        )),
        created = 1, model = "child-model", usage = LLMResponse.Usage(1, 1, 2, 0),
    )
}
