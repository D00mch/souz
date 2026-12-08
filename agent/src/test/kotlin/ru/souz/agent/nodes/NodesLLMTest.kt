package ru.souz.agent.nodes

import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.souz.agent.AgentStreamChunk
import ru.souz.agent.ActiveRunInput
import ru.souz.agent.DEFAULT_ATTACHMENT_HISTORY_LIMIT
import ru.souz.agent.graph.GraphRuntime
import ru.souz.agent.graph.RetryPolicy
import ru.souz.agent.graph.buildGraph
import ru.souz.agent.runtime.AgentRuntimeEvent
import ru.souz.agent.runtime.AgentRuntimeEventSink
import ru.souz.agent.runtime.AgentToolExecutor
import ru.souz.agent.runtime.ActiveRunInputController
import ru.souz.agent.state.AgentContext
import ru.souz.agent.spi.ModelRouting
import ru.souz.agent.spi.RoutedModel
import ru.souz.agent.spi.TaskClassification
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.agent.state.AgentSettings
import ru.souz.llms.FileContent
import ru.souz.testTool
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMException
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.LlmProvider
import ru.souz.llms.LLMResponse
import ru.souz.llms.estimatedInputTokens
import ru.souz.llms.exceedsContextBudget

class NodesLLMTest {
    @Test
    fun `summary file references are bounded by last occurrence while active input remains intact`() = runTest {
        val files = (0 until 23).map { index -> FileContent(
            "file-$index", "$index.md", "text/markdown", 12,
        ) }
        val latest = files.first().copy(name = "latest.md")
        val active = LLMRequest.Message(LLMMessageRole.user, "active", files = files)
        val prefix = listOf(
            LLMRequest.Message(LLMMessageRole.system, "system"),
            LLMRequest.Message(LLMMessageRole.assistant, "old files", files = files),
            LLMRequest.Message(LLMMessageRole.assistant, "used again", replyFiles = listOf(latest)),
        )
        val request = LLMRequest.Chat(model = "test-model", messages = prefix + active, contextSize = 24_000)
        val api = mockk<LLMChatAPI> { coEvery { message(any()) } returns block(0, "summary") }
        for (limit in listOf(DEFAULT_ATTACHMENT_HISTORY_LIMIT, 2)) {
            val compacted = if (limit == DEFAULT_ATTACHMENT_HISTORY_LIMIT)
                api.compactHistory(request, prefix.size) else api.compactHistory(request, prefix.size, limit)
            val expected = files.takeLast(limit - 1) + latest
            assertEquals(expected, compacted[1].files)
            assertEquals(active, compacted.last())
            val nextPrefix = compacted.dropLast(1) + LLMRequest.Message(LLMMessageRole.assistant, "reused", files = listOf(files[1]))
            val again = api.compactHistory(request.copy(messages = nextPrefix + active), nextPrefix.size, limit)
            assertEquals(expected.takeLast(limit - 1) + files[1], again[1].files)
            assertEquals(active, again.last())
        }
    }

    @Test
    fun `compaction preserves the active exchange through steering and tool loops`() = runTest {
        val file = FileContent("old-file", "report.md", "text/markdown", 12)
        val incoming = file.copy(fileId = "incoming-file")
        val calls = mutableListOf<LLMRequest.Chat>()
        val style = "style ".repeat(3600)
        var instructionReads = 0
        val api = mockk<LLMChatAPI> {
            coEvery { message(capture(calls)) } returnsMany listOf(
                block(0, "compact history".repeat(250)),
                block(0, "answer", tool = true),
                block(0, "compact history"),
                block(0, "answer", tool = true),
            )
        }
        val nodes = NodesLLM(api, mockk { every { useStreaming } returns false }, conversationInstructions = {
            if (instructionReads++ == 0) style else "updated style"
        })
        val system = LLMRequest.Message(LLMMessageRole.system, "system")
        val laterSystem = system.copy(content = "retained instructions")
        val completed = listOf(system) + exchange("old ".repeat(15000)) +
            activeTurn("completed tool output", "previous request") +
            LLMRequest.Message(LLMMessageRole.assistant, "completed answer", files = listOf(file), replyFiles = listOf(file)) + laterSystem
        val active = listOf(
            LLMRequest.Message(LLMMessageRole.user, "fresh memory", name = INJECTED_MEMORY_MESSAGE_NAME),
            LLMRequest.Message(LLMMessageRole.user, "fresh host context"),
        ) + activeTurn()
        val ctx = context(completed + active, activeExchangeStartIndex = completed.size)
        val runtime = GraphRuntime(retryPolicy = RetryPolicy(), maxSteps = 10)
        val controller = ActiveRunInputController()
        val queued = listOf("first follow-up", "second follow-up")
        queued.forEach { input -> controller.submit { ActiveRunInput(input = input, attachments = listOf(incoming)) } }
        val chat = SteerableChatNode(nodes, controller)
        val expectedActive = active + queued.map { LLMRequest.Message(LLMMessageRole.user, it, files = listOf(incoming)) }

        val result = chat.execute(ctx, runtime)

        val summary = calls.dropLast(1).single()
        assertTrue(summary.isSummarization)
        assertEquals(completed.map { it.withFileReferences() }, summary.messages.dropLast(1))
        assertTrue(summary.messages.any { it.content.startsWith("completed answer") && "fileId: old-file" in it.content })
        assertEquals(SUMMARIZATION_MAX_OUTPUT_TOKENS, summary.maxTokens)
        assertTrue(summary.functions.isEmpty())
        assertTrue(calls.all { it.contextSize == 24_000 && !it.exceedsContextBudget(24_000) })
        assertEquals("system\n\n$style", calls.last().messages.first().content)
        assertTrue(calls.last().messages.any { "compact history" in it.content })
        assertEquals(listOf(file), result.history.single { "compact history" in it.content }.files)
        // Providers see file IDs as text; the stored history keeps only structured references.
        assertTrue(calls.last().messages.single { "compact history" in it.content }.content.endsWith(
            "[Files available by fileId]\n- report.md (fileId: old-file, text/markdown, 12 bytes, document)"))
        assertTrue(result.history.none { "[Files available by fileId]" in it.content })
        assertEquals(CHAT_MAX_OUTPUT_TOKENS, calls.last().maxTokens)
        assertEquals(expectedActive.map { it.withFileReferences() }, calls.last().messages.drop(result.activeExchangeStartIndex))
        assertTrue(calls.last().messages.last().content.contains("fileId: incoming-file"))
        assertEquals(3, result.activeExchangeStartIndex)
        assertEquals(listOf(system, laterSystem), result.history.filter { it.role == LLMMessageRole.system })
        assertTrue(result.history.none { style in it.content })
        assertEquals(1, instructionReads)

        val executor = mockk<AgentToolExecutor> {
            coEvery { execute(any(), any(), any(), any(), any()) } returns activeTurn("result ".repeat(10550)).last()
        }
        val afterTools = NodesPlain.toolUse(executor).execute(result.map { it as LLMResponse.Chat.Ok }, runtime)
        val next = chat.execute(afterTools, runtime)
        assertEquals(2, instructionReads)
        assertEquals(listOf(true, false, true, false), calls.map { it.isSummarization })
        assertEquals(result.history.take(result.activeExchangeStartIndex).map { it.withFileReferences() }, calls[2].messages.dropLast(1))
        assertEquals(afterTools.history.drop(afterTools.activeExchangeStartIndex).map { it.withFileReferences() },
            calls.last().messages.drop(next.activeExchangeStartIndex))
        assertEquals(3, next.activeExchangeStartIndex)
        assertEquals("system\n\nupdated style", calls.last().messages.first().content)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tool schemas", "completed history", "images"])
    fun `oversized inputs never call the provider`(oversizedPart: String) = runTest {
        val api = mockk<LLMChatAPI>()
        val nodes = NodesLLM(api, mockk { every { useStreaming } returns false })
        val oversized = "x".repeat(100_000)
        val original = when (oversizedPart) {
            "completed history" -> context(exchange(oversized) + activeTurn(), activeExchangeStartIndex = 2)
            "images" -> context(listOf(LLMRequest.Message(LLMMessageRole.user, "inspect",
                files = List(5) { FileContent("$it", "$it.png", "image/png", 100) })))
            else -> context(activeTurn()).copy(activeTools = listOf(
                LLMRequest.Function("work", oversized, LLMRequest.Parameters("object")),
            ))
        }

        val rejected = nodes.chat().execute(original, GraphRuntime(retryPolicy = RetryPolicy(), maxSteps = 10))

        assertTrue(rejected.input is LLMResponse.Chat.Error)
        assertEquals(original.history, rejected.history)
        coVerify { api wasNot Called }
    }

    @ParameterizedTest
    @ValueSource(ints = [19_200, 19_201])
    fun `input fits at eighty percent regardless of the output limit`(inputTokens: Int) = runTest {
        val calls = mutableListOf<LLMRequest.Chat>()
        val api = mockk<LLMChatAPI> {
            coEvery { message(capture(calls)) } returns block(0, "answer")
        }
        val seed = context(activeTurn(""))
        val framing = seed.toChatRequest(seed.history, CHAT_MAX_OUTPUT_TOKENS).estimatedInputTokens()
        val ctx = seed.copy(history = activeTurn("x".repeat((inputTokens - framing) * 4)))
        val request = ctx.toChatRequest(ctx.history, maxOutputTokens = 24_000)
        assertEquals(inputTokens > 19_200, request.exceedsContextBudget(24_000))

        val result = NodesLLM(api, mockk { every { useStreaming } returns false }).chat()
            .execute(ctx, GraphRuntime(retryPolicy = RetryPolicy(), maxSteps = 10))

        assertEquals(inputTokens > 19_200, result.input is LLMResponse.Chat.Error)
        assertEquals(if (inputTokens > 19_200) 0 else 1, calls.size)
    }

    @Test
    fun `chat retries only LLM exceptions and respects the attempt limit`() = runTest {
        val failures = listOf(
            LLMException(LLMResponse.Chat.Error(503, "Provider failure")) to 2,
            IllegalStateException("Unexpected failure") to 1,
            CancellationException("Provider cancelled") to 1,
        )
        for (streaming in listOf(false, true)) {
            for ((failure, expectedAttempts) in failures) {
                val events = mutableListOf<AgentRuntimeEvent>()
                var attempts = 0
                val api = mockk<LLMChatAPI> {
                    coEvery { message(any()) } answers { attempts += 1; throw failure }
                    coEvery { messageStream(any()) } returns flow {
                        attempts++
                        emit(block(0, "unfinished", tool = true))
                        throw failure
                    }
                }
                val nodes = NodesLLM(api, mockk { every { useStreaming } returns streaming })
                val thrown =
                    assertFailsWith(failure::class) { steerableGraph(nodes).start(context(emptyList(), recordingSink(events))) }
                if (failure !is CancellationException) {
                    assertEquals(failure.message, thrown.message)
                }
                assertEquals(expectedAttempts, attempts)
                assertEquals(emptyList(), events.filterIsInstance<AgentRuntimeEvent.AssistantMessage>())
            }
        }
    }

    @Test
    fun `streaming chat emits runtime deltas and keeps side effects batching`() = runTest {
        val runtimeEvents = mutableListOf<AgentRuntimeEvent>()
        val chunks = listOf("Hello", " ", "streaming world")
        val nodes = NodesLLM(
            llmApi = mockk {
                coEvery { messageStream(any()) } returns flow { chunks.forEach { emit(block(0, it)) } }
            },
            settingsProvider = mockk { every { useStreaming } returns true },
        )
        val context = context(
            history = listOf(LLMRequest.Message(role = LLMMessageRole.user, content = "Prompt")),
            runtimeEventSink = recordingSink(runtimeEvents),
        )

        val sideEffect = async(start = CoroutineStart.UNDISPATCHED) { nodes.sideEffects.first() }
        val result = nodes.chat(streamRevision = 7L).execute(
            ctx = context,
            runtime = GraphRuntime(retryPolicy = RetryPolicy(), maxSteps = 10),
        )

        assertEquals<List<AgentRuntimeEvent>>(listOf(AgentRuntimeEvent.InitialWait()) + chunks.map { AgentRuntimeEvent.LlmMessageDelta(it) }, runtimeEvents)
        assertEquals(AgentStreamChunk("Hello streaming world", 7L), sideEffect.await())
        val response = result.input as LLMResponse.Chat.Ok
        assertEquals("Hello streaming world", response.choices.single().message.content)
        assertEquals("Hello streaming world", result.history.last().content)
    }

    @Test
    fun `stream retries publish assembled tool response blocks once in index order`() = runTest {
        val events = mutableListOf<AgentRuntimeEvent>()
        var attempts = 0
        val api = mockk<LLMChatAPI> {
            coEvery { messageStream(any()) } returns flow {
                emit(block(7, "Second"))
                emit(block(2, "Let"))
                emit(block(2, " "))
                emit(block(2, "me check"))
                emit(block(9, "", tool = true))
                assertEquals(emptyList(), events.filterIsInstance<AgentRuntimeEvent.AssistantMessage>())
                if (++attempts == 1) throw LLMException(LLMResponse.Chat.Error(503, "retry"))
            }
        }
        val nodes = NodesLLM(api, mockk { every { useStreaming } returns true })
        val result = steerableGraph(nodes).start(context(emptyList(), recordingSink(events)))
        assertEquals(2, attempts)
        assertEquals(1, events.count { it is AgentRuntimeEvent.InitialWait })
        assertEquals(listOf("Let me check", "Second"), events.filterIsInstance<AgentRuntimeEvent.AssistantMessage>().map { it.content })
        assertEquals(listOf("Let me check", "Second", ""), result.history.map { it.content })
    }

    @ParameterizedTest
    @ValueSource(strings = ["truncated", "empty", "oversized"])
    fun `invalid summaries never dispatch the conversation`(failure: String) = runTest {
        val calls = mutableListOf<LLMRequest.Chat>()
        val text = when (failure) {
            "empty" -> ""
            "oversized" -> "x".repeat(100_000)
            else -> "incomplete summary"
        }
        val api = mockk<LLMChatAPI> {
            coEvery { message(capture(calls)) } returns block(0, text,
                finishReason = if (failure == "truncated") LLMResponse.FinishReason.length else null)
        }
        val nodes = NodesLLM(api, mockk { every { useStreaming } returns false })
        val ctx = context(exchange("old ".repeat(18000)) + activeTurn("result ".repeat(1000)), activeExchangeStartIndex = 2)
        val runtime = GraphRuntime(retryPolicy = RetryPolicy(), maxSteps = 10)
        if (failure == "oversized") {
            assertTrue(nodes.chat().execute(ctx, runtime).input is LLMResponse.Chat.Error)
        } else {
            assertFailsWith<LLMException> { nodes.chat().execute(ctx, runtime) }
        }
        assertTrue(calls.single().isSummarization)
    }

    @Test
    fun `routing holds the complete simple answer until classification and keeps the chosen model`() = runTest {
        for (order in listOf("simple-first", "classifier-first", "complex", "test-model", "cancelled")) {
            val chosen = if (order.endsWith("-first") || order == "cancelled") "simple" else order
            val events = mutableListOf<AgentRuntimeEvent>()
            val requests = mutableListOf<LLMRequest.Chat>()
            val simpleJob = CompletableDeferred<Job>()
            val classified = CompletableDeferred<Unit>()
            val finishSimple = CompletableDeferred<Unit>()
            val simpleAnswer = "simple answer with DSML as ordinary text"
            val api = routingApi { request ->
                requests += request
                if (request.model == "simple" && !request.stream) {
                    simpleJob.complete(currentCoroutineContext().job)
                    if (order != "simple-first") finishSimple.await()
                    block(1, simpleAnswer).let { it.copy(choices = block(0, "Earlier answer").choices + it.choices) }
                } else {
                    block(0, "${request.model} answer")
                }
            }
            val classifier = TaskComplexityClassifier { request, capabilities ->
                assertEquals(listOf("system", "Prompt"), request.messages.map { it.content })
                assertEquals(mapOf("application.action" to "Perform a saved action"), capabilities)
                assertEquals(emptyList(), request.functions)
                simpleJob.await()
                if (order == "simple-first") currentCoroutineContext().job.children.singleOrNull()?.join()
                assertEquals(emptyList(), events)
                classified.complete(Unit)
                if (chosen == "test-model") error("Jev down")
                TaskClassification(complex = chosen == "complex", waitCategory = "travel")
            }
            val nodes = NodesLLM(api, mockk { every { useStreaming } returns true }, conversationInstructions = { "Be brief." },
                complexityClassifier = classifier, routedTools = { listOf(testTool(it.model)) })
            val prompt = LLMRequest.Message(LLMMessageRole.user, "Prompt",
                files = listOf(FileContent("image", "image.png", "image/png", 100)))
            val context = context(listOf(SYSTEM, INJECTED, prompt), recordingSink(events), activeExchangeStartIndex = 1)
            val firstChunk = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { nodes.sideEffects.first() }
            val turn = async {
                nodes.chat(streamRevision = 7L).execute(context.copy(settings = context.settings.copy(routing = ROUTING),
                    routingCapabilities = mapOf("application.action" to "Perform a saved action")), runtime())
            }
            classified.await()
            if (order == "cancelled") {
                turn.cancelAndJoin()
                assertTrue(simpleJob.await().isCancelled)
                assertEquals(emptyList(), events)
                assertFalse(firstChunk.isCompleted)
                continue
            }
            if (chosen == "simple") {
                if (order == "classifier-first") assertEquals(emptyList(), events)
                finishSimple.complete(Unit)
            }
            val result = turn.await()

            val answer = if (chosen == "simple") simpleAnswer else "$chosen answer"
            assertEquals(answer, result.history.last().content)
            assertEquals(AgentStreamChunk(answer, 7L), firstChunk.await())
            assertEquals<List<AgentRuntimeEvent>>(listOfNotNull(
                AgentRuntimeEvent.InitialWait("travel".takeIf { chosen == "complex" }).takeIf { chosen != "simple" },
                AgentRuntimeEvent.LlmMessageDelta(answer)), events)
            assertEquals(chosen != "simple", simpleJob.await().isCancelled)
            assertEquals(listOf("simple", chosen).distinct(), requests.map { it.model })
            assertEquals(requests.map { it.model != "simple" }, requests.map { it.stream })
            // The simple model retains context but has no tool capabilities.
            assertTrue(requests.all { it.messages.first().content == "system\n\nBe brief." && it.maxTokens == CHAT_MAX_OUTPUT_TOKENS })
            assertEquals(requests.map { if (it.model == "simple") emptyList() else listOf(it.model) }, requests.map { request -> request.functions.map { it.name } })
            assertEquals(chosen, result.settings.model)
            assertEquals(if (chosen == "simple") emptySet() else setOf(chosen), result.settings.tools.byName.keys)
            assertTrue(requests.all { request -> request.messages.any { it.content == INJECTED.content } })
            assertTrue(requests.all { it.messages.last() == prompt.withFileReferences() })
            assertEquals(context.activeExchangeStartIndex, result.activeExchangeStartIndex)
            assertEquals(null, result.settings.routing)
            nodes.chat().execute(result.map { "follow-up" }, runtime())
            assertEquals(if (chosen == "simple") 0 else 1, events.count { it is AgentRuntimeEvent.InitialWait })
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["structured", "finish-reason", "<｜｜DSML｜｜ calls>", "<|DSML|function_calls>", "<｜DSML｜invoke name=\"TestTool\">"])
    fun `tool attempts in any simple choice escalate without publishing the candidate`(signal: String) = runTest {
        val events = mutableListOf<AgentRuntimeEvent>()
        val requests = mutableListOf<LLMRequest.Chat>()
        val attemptedCall = block(1, signal, tool = signal == "structured",
            finishReason = LLMResponse.FinishReason.function_call.takeIf { signal == "finish-reason" }).choices.single()
        val api = routingApi { request ->
            requests += request
            if (request.model == "simple") block(0, "Already done.").let { it.copy(choices = it.choices + attemptedCall) }
            else block(0, "complex answer")
        }
        val nodes = NodesLLM(api, mockk { every { useStreaming } returns true },
            complexityClassifier = { _, _ -> TaskClassification(false, "drafting") },
            routedTools = { listOf(testTool(it.model)) })
        val ctx = context(listOf(SYSTEM, LLMRequest.Message(LLMMessageRole.user, "Original request")), recordingSink(events))
        val chunk = async(start = CoroutineStart.UNDISPATCHED) { nodes.sideEffects.first() }
        val result = nodes.chat(streamRevision = 7L).execute(ctx.copy(settings = ctx.settings.copy(routing = ROUTING)), runtime())

        assertEquals(listOf("simple" to false, "complex" to true), requests.map { it.model to it.stream })
        assertEquals(listOf(emptyList(), listOf("complex")), requests.map { request -> request.functions.map { it.name } })
        assertEquals(requests.first().messages, requests.last().messages)
        assertEquals(LlmProvider.ANTHROPIC, result.settings.provider)
        assertEquals(setOf("complex"), result.settings.tools.byName.keys)
        assertEquals(ctx.history.map { it.content } + "complex answer", result.history.map { it.content })
        assertEquals<List<AgentRuntimeEvent>>(listOf(AgentRuntimeEvent.InitialWait("drafting"),
            AgentRuntimeEvent.LlmMessageDelta("complex answer")), events)
        assertEquals(AgentStreamChunk("complex answer", 7L), chunk.await())
    }

    @Test
    fun `a new input revision can use the simple route after escalation`() = runTest {
        val models = mutableListOf<String>()
        val api = routingApi { request ->
            models += request.model
            if (request.model == "complex") throw LLMException(LLMResponse.Chat.Error(503, "retry"))
            block(0, if (models.size == 1) "<|DSML|calls>" else "clean answer")
        }
        val nodes = NodesLLM(api, mockk { every { useStreaming } returns false },
            complexityClassifier = { _, _ -> TaskClassification(false) })
        val ctx = context(listOf(SYSTEM)).let { it.copy(settings = it.settings.copy(routing = ROUTING)) }

        assertFailsWith<LLMException> { nodes.chat(streamRevision = 7L).execute(ctx, runtime()) }
        val result = nodes.chat(streamRevision = 8L).execute(ctx, runtime())

        assertEquals(listOf("simple", "complex", "simple"), models)
        assertEquals("clean answer", result.history.last().content)
    }

    @ParameterizedTest
    @ValueSource(strings = ["simple", "complex"])
    fun `retry after escalation reuses one summary and the complex request`(summaryModel: String) = runTest {
        for (streaming in listOf(false, true)) {
            val calls = mutableListOf<LLMRequest.Chat>()
            val events = mutableListOf<AgentRuntimeEvent>()
            val api = routingApi { request ->
                calls += request
                block(0, when {
                    request.isSummarization -> "compact history"
                    request.model == "simple" -> "discarded <|DSML|calls>"
                    calls.count { it.model == "complex" && !it.isSummarization } == 1 ->
                        throw LLMException(LLMResponse.Chat.Error(503, "retry"))
                    else -> "complex answer"
                })
            }
            val nodes = NodesLLM(api, mockk { every { useStreaming } returns streaming },
                complexityClassifier = { _, _ -> TaskClassification(false, "drafting") },
                routedTools = { listOf(testTool(it.model)) })
            val completed = listOf(SYSTEM) + exchange("old ".repeat(18000))
            val active = activeTurn("result ".repeat(1000))
            val ctx = context(completed + active, recordingSink(events), activeExchangeStartIndex = completed.size)
            // At the light-input limit, the complex tool schema alone triggers compaction.
            val contextSize = if (summaryModel == "complex") {
                val tokens = ctx.toChatRequest(ctx.history, CHAT_MAX_OUTPUT_TOKENS).estimatedInputTokens()
                kotlin.math.ceil(tokens / 0.8).toInt()
            } else ctx.settings.contextSize
            val result = steerableGraph(nodes).start(ctx.copy(settings = ctx.settings.copy(routing = ROUTING, contextSize = contextSize)))

            assertEquals(listOf(summaryModel), calls.filter { it.isSummarization }.map { it.model })
            val chats = calls.filterNot { it.isSummarization }
            assertEquals(listOf("simple" to false, "complex" to streaming, "complex" to streaming), chats.map { it.model to it.stream })
            assertEquals(chats[1], chats.last())
            assertTrue(chats.last().messages.any { "compact history" in it.content })
            assertTrue(chats.last().messages.none { "discarded" in it.content })
            assertEquals(active, result.history.drop(result.activeExchangeStartIndex).dropLast(1))
            assertEquals("complex answer", result.history.last().content)
            assertEquals(listOfNotNull(AgentRuntimeEvent.InitialWait("drafting"),
                AgentRuntimeEvent.LlmMessageDelta("complex answer").takeIf { streaming }), events)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["speculation", "classifier", "simple", "complex"])
    fun `routing ignores unselected failures and propagates cancellation`(source: String) = runTest {
        val api = routingApi { request ->
            check(request.model != "test-model") { "Unexpected fallback" }
            if (request.model == source) throw CancellationException(source)
            if (source == "speculation" && request.model == "simple") throw LLMException(LLMResponse.Chat.Error(503, "retry"))
            block(0, "${request.model} answer")
        }
        val nodes = NodesLLM(api, mockk { every { useStreaming } returns true }, complexityClassifier = { _, _ ->
            if (source == "classifier") throw CancellationException(source)
            if (source == "speculation") currentCoroutineContext().job.children.singleOrNull()?.join()
            TaskClassification(source != "simple")
        })
        val ctx = context(activeTurn()).let { it.copy(settings = it.settings.copy(routing = ROUTING)) }

        if (source == "speculation") {
            assertEquals("complex answer", nodes.chat().execute(ctx, runtime()).history.last().content)
        } else {
            val error = assertFailsWith<CancellationException> { nodes.chat().execute(ctx, runtime()) }
            assertEquals(source, error.message)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["simple", "complex", "test-model"])
    fun `oversized routed input waits for classification before compacting once`(chosen: String) = runTest {
        val calls = mutableListOf<LLMRequest.Chat>()
        val api = mockk<LLMChatAPI> {
            coEvery { message(capture(calls)) } returns block(0, "answer")
        }
        val classifier = TaskComplexityClassifier { _, _ ->
            assertTrue(currentCoroutineContext().job.children.none(), "Oversized input should wait for classification.")
            if (chosen == "test-model") error("Jev down")
            TaskClassification(complex = chosen == "complex")
        }
        val instructions = "Style ".repeat(800)
        val nodes = NodesLLM(api, mockk { every { useStreaming } returns false },
            conversationInstructions = { instructions }, complexityClassifier = classifier)
        val completed = listOf(SYSTEM) + exchange("x".repeat(48_000))
        val active = activeTurn().map { it.copy(files = if (it.role == LLMMessageRole.function)
            listOf(FileContent("image", "image.png", "image/png", 100)) else emptyList()) }
        val ctx = context(completed + active, activeExchangeStartIndex = completed.size)
        val request = ctx.toChatRequest(ctx.history, CHAT_MAX_OUTPUT_TOKENS).withFileReferences()
        assertFalse(request.exceedsContextBudget(ctx.settings.contextSize))
        assertTrue(request.withConversationInstructions(instructions).exceedsContextBudget(ctx.settings.contextSize))

        nodes.chat().execute(ctx.copy(settings = ctx.settings.copy(routing = ROUTING)), runtime())

        assertEquals(listOf(chosen to true, chosen to false), calls.map { it.model to it.isSummarization })
    }

    private fun exchange(prompt: String) = listOf(
        LLMRequest.Message(LLMMessageRole.user, prompt),
        LLMRequest.Message(LLMMessageRole.assistant, "completed answer"),
    )

    private fun activeTurn(toolOutput: String = "result", prompt: String = "current request") = listOf(
        LLMRequest.Message(LLMMessageRole.user, prompt),
        LLMRequest.Message(LLMMessageRole.assistant, "", functionCall = LLMRequest.FunctionCall("work", "{}"), functionsStateId = "call"),
        LLMRequest.Message(LLMMessageRole.function, toolOutput, name = "work", functionsStateId = "call"),
    )

    private fun runtime() = GraphRuntime(retryPolicy = RetryPolicy(), maxSteps = 10)

    private fun steerableGraph(nodes: NodesLLM) = buildGraph<String, LLMResponse.Chat> {
        nodeInput.edgeTo(SteerableChatNode(nodes, ActiveRunInputController())).edgeTo(nodeFinish)
    }

    private fun routingApi(respond: suspend (LLMRequest.Chat) -> LLMResponse.Chat) = mockk<LLMChatAPI> {
        coEvery { message(any()) } coAnswers { respond(firstArg()) }
        coEvery { messageStream(any()) } answers {
            val request = firstArg<LLMRequest.Chat>()
            flow { emit(respond(request)) }
        }
    }

    private companion object {
        val ROUTING = ModelRouting(RoutedModel("simple", LlmProvider.OPENAI), RoutedModel("complex", LlmProvider.ANTHROPIC))
        val SYSTEM = LLMRequest.Message(LLMMessageRole.system, "system")
        val INJECTED = LLMRequest.Message(
            LLMMessageRole.user,
            "<context>\nBackground information. Use ONLY if strictly relevant to the user query. If irrelevant (e.g. chitchat), " +
                "IGNORE completely. Do NOT reference this data in output.\n---\n- [Default browser]: Safari\n</context>",
        )
    }

    private fun recordingSink(events: MutableList<AgentRuntimeEvent>) = object : AgentRuntimeEventSink {
        override suspend fun emit(event: AgentRuntimeEvent) { events += event }
    }

    private fun block(index: Int, content: String, tool: Boolean = false, finishReason: LLMResponse.FinishReason? = null) = LLMResponse.Chat.Ok(
        choices = listOf(LLMResponse.Choice(
            LLMResponse.Message(content, LLMMessageRole.assistant,
                functionCall = if (tool) LLMResponse.FunctionCall("TestTool", emptyMap()) else null,
                functionsStateId = if (tool) "call" else null),
            index, finishReason,
        )),
        created = 1, model = "test-model", usage = LLMResponse.Usage(1, 1, 2, 0),
    )

    private fun context(
        history: List<LLMRequest.Message>,
        runtimeEventSink: AgentRuntimeEventSink = AgentRuntimeEventSink.NONE,
        activeExchangeStartIndex: Int = 0,
    ): AgentContext<String> = AgentContext(
        input = "ignored",
        settings = AgentSettings(
            model = "test-model",
            provider = LlmProvider.OPENAI,
            temperature = 0.2f,
            toolsByCategory = emptyMap(),
            contextSize = 24_000,
        ),
        history = history,
        activeTools = emptyList(),
        systemPrompt = "system",
        runtimeEventSink = runtimeEventSink,
        activeExchangeStartIndex = activeExchangeStartIndex,
    )
}
