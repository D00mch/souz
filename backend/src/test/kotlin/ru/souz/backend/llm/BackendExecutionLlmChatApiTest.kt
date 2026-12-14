package ru.souz.backend.llm

import com.fasterxml.jackson.databind.JsonNode
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.mockk.mockk
import io.mockk.coEvery
import io.mockk.spyk
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.souz.ToolLoopGraphBasedAgent
import ru.souz.agent.state.AgentContext
import ru.souz.agent.state.AgentSettings
import ru.souz.agent.state.AgentTools
import ru.souz.backend.agent.runtime.BackendConversationSettingsProvider
import ru.souz.backend.agent.model.BackendConversationTurnRequest
import ru.souz.db.CodexCredentials
import ru.souz.backend.app.BackendLlmLimits
import ru.souz.backend.settings.service.BackendSettingsProvider
import ru.souz.backend.settings.service.MapBackendServerPreferenceStore
import ru.souz.backend.settings.service.NoLocalModels
import ru.souz.backend.config.NamedLlmConfig
import ru.souz.backend.config.NamedLlmModel
import ru.souz.backend.config.loadNamedModels
import ru.souz.db.SettingsProvider
import ru.souz.backend.app.BackendProviderRetryPolicy
import ru.souz.backend.hooks.HookAuth
import ru.souz.backend.hooks.HookConfig
import ru.souz.backend.hooks.HookDefinition
import ru.souz.backend.hooks.HookLlmBudget
import ru.souz.backend.hooks.HookStore
import ru.souz.backend.hooks.LoadedHook
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.llm.quota.ExecutionQuotaManager
import ru.souz.backend.llm.quota.QuotaExceededException
import ru.souz.backend.metrics.BackendMetrics
import ru.souz.backend.storage.postgres.postgresStorageMapper
import ru.souz.backend.storage.postgres.PostgresDataSourceFactory
import ru.souz.backend.storage.postgres.PostgresUserRepository
import ru.souz.backend.storage.postgres.newPostgresSchema
import ru.souz.backend.storage.postgres.postgresAppConfig
import ru.souz.llms.EmbeddingsModel
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMResponse
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.LlmProvider
import ru.souz.llms.codex.CodexOAuthService
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.http.providerHttpClientDefaults
import ru.souz.llms.local.LocalChatAPI
import ru.souz.llms.restJsonMapper
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Random
import javax.imageio.ImageIO
import kotlin.test.assertContentEquals
import ru.souz.backend.attachments.AttachmentStorage
import ru.souz.backend.attachments.attachmentPng
import ru.souz.backend.attachments.attachmentTest
import ru.souz.backend.attachments.toContent
import ru.souz.backend.common.BackendConfigurationException
import ru.souz.llms.exceedsContextBudget
import ru.souz.llms.runtime.DEFAULT_IMAGE_MODEL
import ru.souz.llms.runtime.ImageGenerationInput
import ru.souz.llms.runtime.ImageSource
import ru.souz.llms.runtime.VisionInput

class BackendExecutionLlmChatApiTest {
    private val pixels = attachmentPng

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `attachment projection capacity spans provider admission and cancellation cleanup across users`() = attachmentTest {
        val files = listOf("user-a", "user-b", "user-c").associateWith {
            storage.save(it, "projection", "screen.png", pixels.inputStream()).toContent()
        }
        runTest {
            for (streaming in listOf(false, true)) for (dedicated in listOf(false, true)) for (perUser in listOf(false, true)) {
                val quotas = ExecutionQuotaManager(BackendLlmLimits(
                    perUserConcurrentExecutions = if (perUser) 1 else 4,
                    globalProviderConcurrency = if (perUser) 4 else 1,
                ))
                val observedStorage = spyk(storage)
                var lookups = 0
                coEvery { observedStorage.get(any(), any()) } coAnswers {
                    lookups++
                    storage.get(firstArg(), secondArg())
                }
                val entered = CompletableDeferred<Unit>()
                val prepared = CompletableDeferred<Unit>()
                val cleanupStarted = CompletableDeferred<Unit>()
                val releaseCleanup = CompletableDeferred<Unit>()
                suspend fun holdProvider() {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            cleanupStarted.complete(Unit)
                            releaseCleanup.await()
                        }
                    }
                }
                fun observed(request: LLMRequest.Chat) = ok(request.model).copy(choices = listOf(LLMResponse.Choice(
                    LLMResponse.Message("Observed screen", LLMMessageRole.assistant, functionsStateId = null), 0, null,
                )))
                val secondUser = if (perUser) "user-a" else "user-b"
                fun input(user: String) = chat(LLMModel.OpenAIGpt52.alias).copy(provider = LlmProvider.OPENAI,
                    messages = listOf(LLMRequest.Message(LLMMessageRole.user, "inspect", files = listOf(files.getValue(user)))))
                suspend fun call(api: BackendExecutionLlmChatApi, request: LLMRequest.Chat) =
                    if (streaming) api.messageStream(request).toList().single() else api.message(request)
                facadeFixture(attachmentStorage = observedStorage, executionQuotas = quotas,
                    visionModel = "AnthropicSonnet45".takeIf { dedicated },
                    providerApiOverride = { StubChatApi(
                        message = { holdProvider(); observed(it) },
                        stream = { flow { holdProvider(); emit(observed(it)) } },
                    ) },
                ).use { first ->
                    facadeFixture(userId = secondUser, attachmentStorage = observedStorage, executionQuotas = quotas,
                        visionModel = "AnthropicSonnet45".takeIf { dedicated },
                        providerApiOverride = {
                            prepared.complete(Unit) // Projection has finished; this call must wait for provider/user admission.
                            StubChatApi(message = { observed(it) }, stream = { flowOf(observed(it)) })
                        },
                    ).use { second ->
                        facadeFixture(userId = "user-c", attachmentStorage = observedStorage, executionQuotas = quotas,
                            visionModel = "CodexGpt61Sol".takeIf { dedicated },
                            providerApiOverride = { StubChatApi(message = { observed(it) }, stream = { flowOf(observed(it)) }) },
                        ).use { third ->
                            val independent = input("user-c").copy(provider = LlmProvider.CODEX, model = LLMModel.CodexGpt61Sol.alias)
                            val running = async { call(first.api, input("user-a")) }
                            entered.await()
                            val admitted = async { call(second.api, input(secondUser)) }
                            prepared.await()
                            val waiting = async { call(third.api, independent) }
                            try {
                                runCurrent()
                                assertEquals(2, lookups, "Queued projections must not access storage")
                                assertFalse(admitted.isCompleted, "Second projection waits for provider/user admission")
                                assertFalse(waiting.isCompleted, "Projection capacity is shared across users and providers")
                                assertIs<LLMResponse.Chat.Ok>(call(third.api, independent.copy(messages = listOf(
                                    LLMRequest.Message(LLMMessageRole.user, "text only")))))
                                assertIs<LLMResponse.Chat.Ok>(call(third.api, independent.copy(isSummarization = true)))
                                assertEquals(2, lookups, "Text and summaries bypass projection without loading files")
                                running.cancel()
                                cleanupStarted.await()
                                runCurrent()
                                assertEquals(2, lookups, "Cancellation cleanup still owns projection capacity")
                                assertFalse(waiting.isCompleted)
                                waiting.cancelAndJoin()
                                assertEquals(2, lookups, "Cancelling a queued projection must not load its image")
                            } finally {
                                releaseCleanup.complete(Unit)
                                running.cancelAndJoin()
                                waiting.cancelAndJoin()
                            }
                            assertIs<LLMResponse.Chat.Ok>(admitted.await())
                            assertIs<LLMResponse.Chat.Ok>(call(third.api, independent))
                            assertEquals(3, lookups, "Capacity is reusable after cleanup and queued cancellation")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `image streams load only on collection and release capacity after storage or provider failure`() = attachmentTest {
        val file = storage.save("user-a", "stream", "screen.png", pixels.inputStream()).toContent()
        for (dedicated in listOf(false, true)) {
            val observedStorage = spyk(storage)
            var lookups = 0
            var storageFailure = true
            var providerFailure = false
            coEvery { observedStorage.get(any(), any()) } coAnswers {
                lookups++
                if (storageFailure) error("storage unavailable")
                storage.get(firstArg(), secondArg())
            }
            val requests = mutableListOf<LLMRequest.Chat>()
            fun respond(request: LLMRequest.Chat): LLMResponse.Chat {
                requests += request
                if (providerFailure) error("provider unavailable")
                return ok(request.model).copy(choices = listOf(LLMResponse.Choice(
                    LLMResponse.Message("Observed screen", LLMMessageRole.assistant, functionsStateId = null), 0, null,
                )))
            }
            facadeFixture(attachmentStorage = observedStorage, visionModel = "AnthropicSonnet45".takeIf { dedicated },
                providerApiOverride = { StubChatApi(message = ::respond, stream = { flowOf(respond(it)) }) },
            ).use { fixture ->
                val input = chat(LLMModel.OpenAIGpt52.alias).copy(messages = listOf(
                    LLMRequest.Message(LLMMessageRole.user, "inspect", files = listOf(file))))
                val stream = fixture.api.messageStream(input)
                assertEquals(0, lookups, "An uncollected stream retains only references")
                repeat(3) { assertFailsWith<IllegalStateException> { stream.toList() } }
                assertEquals(3, lookups)
                storageFailure = false
                providerFailure = true
                repeat(3) { assertFailsWith<IllegalStateException> { stream.toList() } }
                providerFailure = false
                repeat(2) { assertIs<LLMResponse.Chat.Ok>(stream.toList().single()) }
                assertEquals(8, lookups, "Each collection prepares a fresh request and releases capacity on exit")
                val imageRequests = requests.filter { it.messages.any { message -> !message.attachments.isNullOrEmpty() } }
                assertEquals(5, imageRequests.size, "Repeated collection cannot reuse a retained analysis or projection")
            }
        }
    }

    @Test
    fun `local ViewImage retains native paths through inference and never falls back with pixels`() = runTest {
        val settings = LlmSettingsStub().apply {
            gigaModel = LLMModel.LocalGemma4_E2B_It
            contextSize = 24_000
        }
        val paths = mutableListOf<java.nio.file.Path>()
        var fail = false
        var calls = 0
        facadeFixture(settingsProvider = settings,
            providerApiOverride = { provider ->
                assertEquals(LlmProvider.LOCAL, provider)
                StubChatApi(message = { request ->
                    calls++
                    assertEquals(settings.gigaModel.alias, request.model)
                    assertEquals("compare", request.messages.single().content)
                    paths.clear()
                    paths.addAll(request.messages.single().attachments.orEmpty().map { java.nio.file.Path.of(it) })
                    assertEquals(2, paths.size)
                    paths.forEach { assertContentEquals(pixels, java.nio.file.Files.readAllBytes(it)) }
                    if (fail) LLMResponse.Chat.Error(503, "local failure") else ok(request.model).copy(
                        choices = listOf(LLMResponse.Choice(
                            LLMResponse.Message("Observed", LLMMessageRole.assistant, functionsStateId = null), 0, null,
                        )),
                    )
                })
            },
        ).use { fixture ->
            val input = VisionInput(List(2) { ImageSource.read(pixels) }, "compare")
            fixture.api.visionGateway.analyze(input)
            paths.forEach { assertFalse(java.nio.file.Files.exists(it)) }
            fail = true
            assertFailsWith<IllegalStateException> { fixture.api.visionGateway.analyze(input) }
            paths.forEach { assertFalse(java.nio.file.Files.exists(it)) }
            assertEquals(2, calls)
        }
    }

    @Test
    fun `image projections keep the last five sources and survive storage removal between retries`() = attachmentTest {
        for (streaming in listOf(false, true)) {
            val sources = (0..5).map { storage.save("user-a", "$streaming:$it", "$it.png", pixels.inputStream()) }
            val requests = mutableListOf<LLMRequest.Chat>()
            suspend fun respond(request: LLMRequest.Chat): LLMResponse.Chat {
                requests += request
                assertEquals(5, request.messages.last().attachments!!.size)
                assertFalse(sources.first().id.toString() in request.messages.last().content)
                sources.takeLast(5).forEach { assertTrue(it.id.toString() in request.messages.last().content) }
                if (requests.size == 1) {
                    sources.forEach { objects.delete(it) }
                    return LLMResponse.Chat.Error(429, "retry")
                }
                assertEquals(requests.first(), request)
                return ok(request.model)
            }
            facadeFixture(settingsProvider = LlmSettingsStub().apply { contextSize = 64_000 },
                attachmentStorage = storage, retryPolicy = BackendProviderRetryPolicy(max429Retries = 1),
                providerApiOverride = { StubChatApi(message = ::respond, stream = { flowOf(respond(it)) }) },
            ).use { fixture ->
                val input = chat(LLMModel.OpenAIGpt52.alias).copy(messages = listOf(
                    LLMRequest.Message(LLMMessageRole.user, "inspect", files = sources.map { it.toContent() }),
                ))
                val oversized = input.copy(messages = input.messages + LLMRequest.Message(LLMMessageRole.function, "x".repeat(100_000)))
                assertFalse(oversized.exceedsContextBudget(64_000, includeImageReferences = false))
                assertIs<LLMResponse.Chat.Error>(if (streaming) fixture.api.messageStream(oversized).toList().single()
                    else fixture.api.message(oversized))
                assertTrue(requests.isEmpty())
                val result = if (streaming) fixture.api.messageStream(input).toList().single() else fixture.api.message(input)
                assertIs<LLMResponse.Chat.Ok>(result)
                assertEquals(2, requests.size)
                assertTrue(input.messages.single().attachments.isNullOrEmpty())
            }
        }
    }

    @Test
    fun `unavailable historical images become request-local notes across later text turns`() = attachmentTest {
        val gif = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "gif", it)
        }.toByteArray()
        val unsupported = storage.save("user-a", "gif", "image.gif", gif.inputStream())
        val broken = storage.save("user-a", "broken", "broken.png", pixels.copyOf(33).inputStream())
        val unavailable = listOf("missing", "hash", "size").map { storage.save("user-a", it, "$it.png", pixels.inputStream()) }
        objects.delete(unavailable[0])
        objects.put(unavailable[1], pixels.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() })
        objects.put(unavailable[2], pixels.copyOf(pixels.size - 1))
        val files = (listOf(unsupported, broken) + unavailable).map { it.toContent() }
        val history = listOf(LLMRequest.Message(LLMMessageRole.user, "inspect", files = files))
        facadeFixture(attachmentStorage = storage, providerApiOverride = { StubChatApi(message = { request ->
            assertTrue(request.messages.all { it.attachments.isNullOrEmpty() })
            val content = request.messages.first().content
            assertTrue("unsupported, damaged or too large" in content)
            files.forEach { assertTrue("Image ${it.fileId} unavailable;" in content) }
            ok(request.model)
        }) }).use { fixture ->
            for (messages in listOf(history, history + LLMRequest.Message(LLMMessageRole.user, "continue in text"))) {
                assertIs<LLMResponse.Chat.Ok>(fixture.api.message(chat(LLMModel.OpenAIGpt52.alias).copy(messages = messages)))
            }
            assertEquals("inspect", history.single().content)
            assertEquals(files, history.single().files)
        }
    }

    @Test
    fun `large historical images and near budget questions stay within the dedicated vision limits`() = attachmentTest(maxFileBytes = 20_000_000) {
        val raster = BufferedImage(2048, 2048, BufferedImage.TYPE_INT_RGB)
        val random = Random(1)
        for (y in 0 until raster.height) for (x in 0 until raster.width) raster.setRGB(x, y, random.nextInt())
        val pixels = ByteArrayOutputStream().also { ImageIO.write(raster, "png", it) }.toByteArray()
        raster.flush()
        assertTrue(pixels.size * 4L / 3 > 10_000_000)
        val file = storage.save("user-a", "noise", "noise.png", pixels.inputStream()).toContent()
        val question = "CURRENT_REQUEST " + "x".repeat(64_000)
        val input = chat("QwenMax").copy(provider = LlmProvider.QWEN, contextSize = 24_000, messages = listOf(
            LLMRequest.Message(LLMMessageRole.user, question, files = listOf(file)),
        ))
        var visionCalls = 0
        facadeFixture(settingsProvider = LlmSettingsStub().apply { contextSize = 24_000 },
            attachmentStorage = storage, visionModel = "AnthropicSonnet45",
            providerApiOverride = { StubChatApi(message = { request ->
                assertFalse(request.exceedsContextBudget(24_000, includeImageReferences = false))
                if (request.provider == LlmProvider.ANTHROPIC) {
                    visionCalls++
                    val message = request.messages.single()
                    assertEquals(1, "CURRENT_REQUEST".toRegex().findAll(message.content).count())
                    assertEquals(1, message.attachments!!.size)
                    assertTrue(message.attachments!!.single().substringAfter(',').length <= ImageSource.MAX_VISION_ENCODED_BYTES)
                } else assertTrue(request.messages.all { it.attachments.isNullOrEmpty() })
                ok(request.model).copy(choices = listOf(LLMResponse.Choice(
                    LLMResponse.Message("Observed noise", LLMMessageRole.assistant, functionsStateId = null), 0, null,
                )))
            }) },
        ).use { fixture ->
            assertIs<LLMResponse.Chat.Ok>(fixture.api.message(input))
            assertIs<LLMResponse.Chat.Ok>(fixture.api.message(input.copy(messages = input.messages +
                LLMRequest.Message(LLMMessageRole.user, "describe again"))))
            assertEquals(2, visionCalls)
            assertEquals(question, input.messages.single().content)
            assertTrue(input.messages.single().attachments.isNullOrEmpty())
        }
    }

    @Test
    fun `named text routes and streams share one visual analysis across retries and fallbacks`() = attachmentTest {
        val files = (1..2).map { storage.save("user-a", "source-$it", "$it.png", pixels.inputStream()).toContent() }
        val input = chat("text-chain").copy(provider = LlmProvider.OPENAI, messages = listOf(
            LLMRequest.Message(LLMMessageRole.user, "compare these screenshots", files = files),
        ))
        var visionCalls = 0
        var mainCalls = 0
        var visionFail = false
        val models = NamedLlmConfig(listOf("text", "vision", "backup").associateWith {
            NamedLlmModel.OpenAI("upstream-$it", "https://$it.test/v1", "$it-key")
        }, cascades = mapOf("text-chain" to listOf("text", "backup")))
        facadeFixture(llmConfig = models, attachmentStorage = storage, visionModel = "vision",
            retryPolicy = BackendProviderRetryPolicy(max429Retries = 1),
            providerApiOverride = { StubChatApi(message = { request ->
                if (request.model == "upstream-vision") {
                    visionCalls++
                    assertEquals(2, request.messages.sumOf { it.attachments.orEmpty().size })
                    if (visionFail) LLMResponse.Chat.Error(503, "no vision") else
                        ok(request.model).copy(choices = listOf(LLMResponse.Choice(
                            LLMResponse.Message("TWO_SCREENS", LLMMessageRole.assistant, functionsStateId = null), 0, null,
                        )))
                } else {
                    assertTrue(request.messages.all { it.attachments.isNullOrEmpty() })
                    assertTrue("TWO_SCREENS" in request.messages.last().content)
                    if (request.model == "upstream-text") LLMResponse.Chat.Error(if (mainCalls++ == 0) 429 else 503, "retry")
                    else ok(request.model)
                }
            }, stream = { request ->
                assertEquals("upstream-text", request.model)
                assertTrue(request.messages.all { it.attachments.isNullOrEmpty() })
                assertTrue("TWO_SCREENS" in request.messages.last().content)
                flowOf(ok(request.model))
            }) },
        ).use { fixture ->
            assertEquals("upstream-backup", assertIs<LLMResponse.Chat.Ok>(fixture.api.message(input)).model)
            assertEquals(1, visionCalls, "Text retries and fallback reuse the analysis")
            fixture.api.messageStream(input).toList()
            assertEquals(2, visionCalls)
            assertEquals(files, input.messages.single().files)
            assertTrue(input.messages.single().attachments.isNullOrEmpty(), "Input projection must not mutate history")
            visionFail = true
            assertFailsWith<IllegalStateException> {
                fixture.api.visionGateway.analyze(VisionInput(List(2) { ImageSource.read(pixels) }, "compare"))
            }
            assertEquals(3, visionCalls, "The explicit vision route receives images directly without text fallback")
        }
    }

    @Test
    fun `dedicated vision uses its own model retries and accounting without the text cascade or S3`() = runTest {
        val requests = mutableListOf<LLMRequest.Chat>()
        var failure: Int? = 503
        var cancel = false
        val input = VisionInput(listOf(ImageSource.read(pixels)), "read the label")
        facadeFixture(
            settingsProvider = LlmSettingsStub().apply { gigaModel = LLMModel.QwenMax },
            visionModel = "CodexGpt61Sol",
            llmConfig = NamedLlmConfig(reasoningEfforts = mapOf("gpt-6.1-sol" to "low")),
            retryPolicy = BackendProviderRetryPolicy(max429Retries = 1),
            providerApiOverride = { provider ->
                assertEquals(LlmProvider.CODEX, provider)
                StubChatApi(message = { request ->
                    requests += request
                    if (cancel) throw CancellationException("stop vision")
                    val status = failure.also { failure = null }
                    if (status != null) LLMResponse.Chat.Error(status, "vision unavailable") else
                        ok(request.model, usage(7, 3, 10, 0)).copy(choices = listOf(LLMResponse.Choice(
                            LLMResponse.Message("Label", LLMMessageRole.assistant, functionsStateId = null), 0, null,
                        )))
                })
            },
        ).use { fixture ->
            fixture.api.visionGateway.analyze(input)
            assertEquals(2, requests.size)
            requests.forEach {
                assertEquals("gpt-6.1-sol", it.model)
                assertEquals("low", it.reasoningEffort)
                assertEquals("read the label", it.messages.single().content)
                assertEquals(1, it.messages.single().attachments!!.size)
                assertTrue(it.functions.isEmpty())
            }
            assertEquals(usage(7, 3, 10, 0), fixture.api.cumulativeUsage())
            failure = 500
            assertFailsWith<IllegalStateException> { fixture.api.visionGateway.analyze(input) }
            assertEquals(3, requests.size, "Vision failure must not call a text-model fallback")
            cancel = true
            assertFailsWith<CancellationException> { fixture.api.visionGateway.analyze(input) }
            assertEquals(4, requests.size)
        }
    }

    @Test
    fun `image selection routes independently of chat through OpenAI named and Codex connections`() = runTest {
        val settings = LlmSettingsStub().apply {
            gigaModel = LLMModel.QwenMax
            codexCredentials = CodexCredentials("codex-test-token", "refresh", "account", Long.MAX_VALUE)
        }
        val encoded = Base64.getEncoder().encodeToString(pixels)
        val requests = mutableListOf<CapturedRequest>()
        val http = HttpClient(MockEngine { request ->
            requests += CapturedRequest(request.url.toString(), request.headers[HttpHeaders.Authorization],
                restJsonMapper.readTree(request.body.toByteArray()))
            if (request.url.host == "chatgpt.com") respond(
                "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"image_generation_call\",\"result\":\"$encoded\"}}\n\n" +
                    "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n",
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
            else respond("""{"data":[{"b64_json":"$encoded"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { providerHttpClientDefaults() }
        val models = NamedLlmConfig(mapOf("named-image" to NamedLlmModel.OpenAI("image-model", "https://images.test/v1", "named-key")))
        facadeFixture(client = http, settingsProvider = settings).use { fixture ->
            val clients = ProviderHttpClients(http, http, mcp = http)
            val selections = listOf(DEFAULT_IMAGE_MODEL, "gpt-image-2", "gpt-image-2.5-flare-2026-09-08", "named-image", "CodexGpt61Sol")
            for (selection in selections) {
                val gateway = ImageModelRoute(selection, models).gateway(
                    settings, clients, CodexOAuthService(settings, http), fixture.api,
                )
                assertContentEquals(pixels, gateway.generate(ImageGenerationInput("draw")).image.bytes)
            }
            assertEquals(selections.take(3) + listOf("image-model", "gpt-6.1-sol"), requests.map { it.body["model"].asText() })
            assertEquals("https://images.test/v1/images/generations", requests[3].url)
            assertEquals(List(3) { "Bearer test-key" } + listOf("Bearer named-key", "Bearer codex-test-token"),
                requests.map { it.authorization })
            for (request in requests) {
                val options = request.body["tools"]?.get(0) ?: request.body
                assertEquals("1024x1024", options["size"].asText())
                assertEquals("medium", options["quality"].asText())
                assertEquals("png", options["output_format"].asText())
            }
            assertFailsWith<BackendConfigurationException> { ImageModelRoute("unknown", models) }
        }
    }


    @Test
    fun `AiTunnel retries have one owner and charge each real attempt`() = runTest {
        PostgresDataSourceFactory.create(postgresAppConfig(newPostgresSchema("aitunnel_retry")).postgres).use { db ->
            PostgresUserRepository(db).ensureUser("user-a")
            for (kind in listOf("chat", "stream", "embeddings")) {
                val store = HookStore(db, HookConfig(llmCallsPerEvent = 3))
                val hook = LoadedHook(HookDefinition(1, "retry-test", "user-a", auth = HookAuth("bearer", "a".repeat(64)), prompt = "Test"))
                val receiptId = store.accept(hook, "{}", null).receiptId
                store.update(receiptId, "running")
                val budget = HookLlmBudget(requireNotNull(store.find("user-a", receiptId)), store)
                var calls = 0
                val delays = mutableListOf<Long>()
                val client = HttpClient(MockEngine { calls++; respond("busy", HttpStatusCode.TooManyRequests) }) {
                    providerHttpClientDefaults()
                }
                facadeFixture(client = client, providerApiOverride = null, hookBudget = budget, delayMillis = { delays += it }).use { fixture ->
                    suspend fun call() {
                        val request = chat(LLMModel.AiTunnelGpt54Mini.alias).copy(provider = LlmProvider.AI_TUNNEL)
                        when (kind) {
                            "chat" -> assertFalse(assertIs<LLMResponse.Chat.Error>(fixture.api.message(request)).retryable)
                            "stream" -> assertFalse(assertIs<LLMResponse.Chat.Error>(fixture.api.messageStream(request).toList().single()).retryable)
                            else -> assertIs<LLMResponse.Embeddings.Error>(fixture.api.embeddings(embeddings(EmbeddingsModel.AiTunnelEmbedding3Small.name)))
                        }
                    }
                    call()
                    assertEquals(3, calls, kind)
                    assertEquals(3, store.find("user-a", receiptId)?.llmCalls)
                    assertEquals(listOf(250L, 500L), delays)
                    assertEquals(3.0, fixture.metrics.registry.get("souz.llm.requests")
                        .tags("provider", "ai_tunnel", "outcome", "error").counter().count())
                    assertEquals("hook_execution_llm_limit", assertFailsWith<BackendV1Exception> { call() }.code)
                    assertEquals(3, calls)
                    assertEquals(2, delays.size, "Budget rejection must not retry")
                }
            }
        }
    }

    @Test
    fun `raw routes preserve IDs across providers retries and stream accounting`() = runTest {
        val requests = mutableListOf<Pair<LlmProvider, LLMRequest.Chat>>()
        val delays = mutableListOf<Long>()
        facadeFixture(
            initialUsage = usage(10, 5, 15, 2),
            retryPolicy = BackendProviderRetryPolicy(max429Retries = 1, backoffBaseMs = 5, backoffMaxMs = 100),
            delayMillis = { delays += it },
            providerApiOverride = { provider ->
                var attempts = 0
                StubChatApi(
                    message = { body ->
                        requests += provider to body
                        if (attempts++ == 0) LLMResponse.Chat.Error(429, "retry-after=17") else ok(body.model, usage(3, 2, 5, 1))
                    },
                    stream = { body ->
                        requests += provider to body
                        flowOf(ok(body.model, usage(2, 0, 2, 0)), ok(body.model, usage(2, 3, 5, 0)))
                    },
                )
            },
        ).use { fixture ->
            listOf(LlmProvider.OPENAI, LlmProvider.ANTHROPIC, LlmProvider.CODEX).forEach { provider ->
                val request = chat("Custom/Deployment").copy(provider = provider)
                assertIs<LLMResponse.Chat.Ok>(fixture.api.message(request))
                assertEquals(2, fixture.api.messageStream(request).toList().size)
                assertEquals(List(3) { provider to request }, requests.takeLast(3))
                val tags = arrayOf("provider", provider.name.lowercase(), "model", "other")
                val registry = fixture.metrics.registry
                assertEquals(1.0, registry.get("souz.llm.requests").tags(*tags, "outcome", "error").counter().count())
                assertEquals(2.0, registry.get("souz.llm.requests").tags(*tags, "outcome", "success").counter().count())
                assertEquals(if (provider == LlmProvider.ANTHROPIC) 6.0 else 5.0,
                    registry.get("souz.llm.tokens").tags(*tags, "direction", "input").counter().count())
                assertEquals(5.0, registry.get("souz.llm.tokens").tags(*tags, "direction", "output").counter().count())
            }
            assertEquals(listOf(17L, 17L, 17L), delays)
            assertEquals(usage(25, 20, 45, 5), fixture.api.cumulativeUsage())
            val rejected = chat("Custom/Deployment").copy(provider = LlmProvider.GIGA)
            assertIs<LLMResponse.Chat.Error>(fixture.api.message(rejected))
            assertIs<LLMResponse.Chat.Error>(fixture.api.messageStream(rejected).toList().single())
            assertEquals(9, requests.size)
        }
    }

    @Test
    fun `built in selectors normalize to upstream aliases in both chat modes`() = runTest {
        val config = NamedLlmConfig(reasoningEfforts = mapOf("gpt-6.1-sol" to "high"))
        val requests = mutableListOf<LLMRequest.Chat>()
        fun answer(request: LLMRequest.Chat): LLMResponse.Chat {
            requests += request
            return ok(request.model)
        }
        facadeFixture(llmConfig = config, providerApiOverride = {
            StubChatApi(message = ::answer, stream = { flowOf(answer(it)) })
        }).use { fixture ->
            for (provider in listOf(null, LlmProvider.CODEX)) {
                val request = chat("CodexGpt61Sol").copy(provider = provider)
                fixture.api.message(request)
                fixture.api.messageStream(request).toList()
            }
            assertEquals(4, requests.size)
            requests.forEach {
                assertEquals("gpt-6.1-sol", it.model)
                assertEquals(LlmProvider.CODEX, it.provider)
                assertEquals("high", it.reasoningEffort)
            }
        }
    }

    @Test
    fun `only explicit cascades advance on provider failures after retries`() = runTest {
        val primary = "gpt-6.1-sol"
        val backup = "gpt-5.4"
        val config = NamedLlmConfig(cascades = mapOf("pair" to listOf("CodexGpt61Sol", "CodexGpt54")))
        val calls = mutableListOf<String>()
        var failure = LLMResponse.Chat.Error(500, "down")
        fun answer(body: LLMRequest.Chat): LLMResponse.Chat {
            calls += body.model
            if (failure.status == 0) throw CancellationException("stop")
            return if (body.model == primary) failure else ok(body.model)
        }
        facadeFixture(llmConfig = config, retryPolicy = BackendProviderRetryPolicy(max429Retries = 1),
            executionQuotas = ExecutionQuotaManager(BackendLlmLimits(perUserRequestsPerMinute = 100)),
            failureMemory = ModelFailureMemory(threshold = 100),
            providerApiOverride = { StubChatApi(message = { answer(it) }, stream = { flowOf(answer(it)) }) },
        ).use { fixture ->
            for (stream in listOf(false, true)) {
                suspend fun call(name: String) = if (stream) fixture.api.messageStream(chat(name)).toList().single()
                    else fixture.api.message(chat(name))
                failure = LLMResponse.Chat.Error(500, "down")
                assertEquals(failure, call(primary))
                val rejected = listOf(400, 404, 413, 422)
                for (status in rejected + listOf(-1, 401, 402, 403, 408, 429, 500, 503)) {
                    failure = LLMResponse.Chat.Error(status, "down")
                    calls.clear()
                    val switch = status !in rejected
                    assertEquals(if (switch) ok(backup) else failure, call("pair"))
                    val attempts = List(if (status == 429 || status == 503) 2 else 1) { primary }
                    assertEquals(if (switch) attempts + backup else attempts, calls)
                }
                failure = LLMResponse.Chat.Error(404, """{"error":{"code":"model_not_found"}}""")
                assertEquals(ok(backup), call("pair"))
                failure = LLMResponse.Chat.Error(0, "cancel")
                assertFailsWith<CancellationException> { call("pair") }
            }
        }
    }

    @Test
    fun `Codex profiles refresh once and direct vision uses only the primary stage`() = withNamedLlmConfig(
        """{
          "models":{"swift":{"provider":"codex","modelId":"custom","serviceTier":"fast","timeoutMs":1200,
                             "baseUrl":"https://swift.test/","authBaseUrl":"https://issuer.test/"}},
          "reasoningEfforts":{"swift":"low","CodexGpt61Sol":"high"},
          "cascades":{"pair":["swift","CodexGpt61Sol"]}
        }""",
        environment = mapOf("CODEX_BASE_URL" to "https://default.test/"),
    ) { source ->
        runTest {
            val base = BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, source)
            base.codexCredentials = CodexCredentials("expired", "refresh", "account", 0)
            val settings = BackendConversationSettingsProvider(base, "test", null).apply {
                applyRequest(BackendConversationTurnRequest("read", "pair", locale = "en", timeZone = "UTC"), 0f)
            }
            val engine = MockEngine { request ->
                if (request.url.host == "issuer.test") {
                    assertEquals("/oauth/token", request.url.encodedPath)
                    return@MockEngine respond("""{"access_token":"active","refresh_token":"rotated"}""")
                }
                val primary = request.url.host == "swift.test"
                val body = restJsonMapper.readTree(request.body.toByteArray())
                assertEquals("/backend-api/codex/responses", request.url.encodedPath)
                assertEquals("Bearer active", request.headers[HttpHeaders.Authorization])
                assertEquals("account", request.headers["Chatgpt-Account-Id"])
                assertEquals(if (primary) "custom" else "gpt-6.1-sol", body["model"].textValue())
                assertEquals(if (primary) "low" else "high", body.at("/reasoning/effort").textValue())
                assertEquals(if (primary) "priority" else null, body["service_tier"]?.textValue())
                assertEquals(if (primary) "model=custom;tier=priority" else null, request.headers["x-codex-routing-hint"])
                assertEquals(if (primary) 1200L else settings.requestTimeoutMillis, request.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis)
                if (primary) respond("busy", HttpStatusCode.BadGateway)
                else respond("""data: {"type":"response.completed","response":{"output":[{"type":"message","content":"ok"}]}}""" + "\n\n")
            }
            val http = HttpClient(engine) { providerHttpClientDefaults() }
            facadeFixture(llmConfig = base.namedModels, settingsProvider = settings, providerApiOverride = null, client = http).use {
                assertEquals(LlmProvider.CODEX, it.api.currentRoute().provider)
                assertIs<LLMResponse.Chat.Ok>(it.api.message(chat("pair")))
                assertIs<LLMResponse.Chat.Ok>(it.api.messageStream(chat("pair")).toList().single())
                assertFailsWith<IllegalStateException> {
                    it.api.visionGateway.analyze(VisionInput(listOf(ImageSource.read(pixels)), "read"))
                }
                assertEquals(listOf("issuer.test", "swift.test", "default.test", "swift.test", "default.test", "swift.test"),
                    engine.requestHistory.map { call -> call.url.host })
                assertEquals("rotated", settings.codexCredentials?.refreshToken)
                assertEquals(0, it.credentialResolver.calls.get())
            }
        }
    }

    @Test
    fun `cascade cooldown is shared by stage and permits a single trial`() = runTest {
        val time = TestTimeSource()
        val memory = ModelFailureMemory(timeSource = time)
        val config = NamedLlmConfig(cascades = mapOf("pair" to listOf("CodexGpt61Sol", "CodexGpt54")))
        val calls = mutableListOf<String>()
        facadeFixture(llmConfig = config, failureMemory = memory, providerApiOverride = {
            StubChatApi(message = { calls += it.model; LLMResponse.Chat.Error(500, it.model) })
        }).use { fixture ->
            repeat(3) { assertEquals(LLMResponse.Chat.Error(500, "gpt-5.4"), fixture.api.message(chat("pair"))) }
            calls.clear()
            fixture.api.message(chat("pair"))
            assertEquals(listOf("gpt-6.1-sol"), calls)
            time += 5.minutes
            val stage = config.selections.getValue("pair").first()
            assertEquals(listOf(true, false), List(2) { memory.shouldTry(stage) })
            memory.record(stage, failed = false)
            assertTrue(memory.shouldTry(stage))
        }
    }

    @Test
    fun `raw OpenAI deployment uses execution credentials instead of default model`() = runTest {
        val requests = mutableListOf<CapturedRequest>()
        val credentials = CountingCredentialResolver("execution-key")
        facadeFixture(
            credentialResolver = credentials,
            providerApiOverride = null,
            client = recordingClient(requests),
        ).use { fixture ->
            fixture.api.message(chat("My-Deployment/v2").copy(provider = LlmProvider.OPENAI))
            assertEquals("My-Deployment/v2", requests.single().body["model"].asText())
            assertEquals("Bearer execution-key", requests.single().authorization)
            assertEquals(1, credentials.calls.get())
        }
    }

    @Test
    fun `named routes isolate connections and parameters in both modes and summaries`() = withNamedLlmConfig(
        NAMED_LLM_CONFIG
            .replace("\"connection\":\"experiment\"", """"connection":"experiment","parameters":{"thinking":{"type":"disabled"},"reasoning_effort":"low"}""")
            .replace("\"connection\":\"router\"", """"connection":"router","timeoutMs":1200,"parameters":{"thinking":{"type":"enabled"},"reasoning_effort":"low"}"""),
        environment = mapOf("OPENAI_SUMMARIZATION_PARAMETERS" to """{"thinking":{"type":"disabled"},"top_p":0.9}"""),
    ) { source ->
        runTest {
            val requests = mutableListOf<CapturedRequest>()
            val config = source.loadNamedModels()
            val settings = BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, source, config).apply {
                openaiModel = "shared-model"
                openaiBaseUrl = "https://legacy.test/v1"
            }
            facadeFixture(settingsProvider = settings, llmConfig = config, providerApiOverride = null, client = recordingClient(requests)).use { fixture ->
                for ((request, expected) in listOf(
                    chat("test-chat").copy(provider = LlmProvider.OPENAI) to "experiment",
                    chat("tv-agent").copy(provider = LlmProvider.OPENAI) to "router",
                    chat("shared-model").copy(provider = LlmProvider.OPENAI) to "legacy",
                    chat(LLMModel.OpenAICompatibleCustom.alias) to "legacy",
                    chat("test-chat") to "experiment",
                    chat("tv-agent").copy(reasoningEffort = "high") to "router",
                    chat("test-chat").copy(isSummarization = true) to "router",
                )) {
                    val before = requests.size
                    assertIs<LLMResponse.Chat.Ok>(fixture.api.message(request))
                    if (!request.isSummarization) {
                        assertTrue(fixture.api.messageStream(request).toList().any { it is LLMResponse.Chat.Ok })
                    }
                    requests.drop(before).forEach {
                        assertEquals("https://$expected.test/v1/chat/completions", it.url)
                        assertEquals("Bearer " + if (expected == "legacy") "test-key" else "$expected-secret", it.authorization)
                        assertEquals("shared-model", it.body["model"].asText())
                        val thinking = when (expected) { "experiment" -> "disabled"; "router" -> "enabled"; else -> null }
                        assertEquals(thinking, it.body.path("thinking").path("type").textValue())
                        assertEquals(request.reasoningEffort ?: "low".takeIf { expected != "legacy" }, it.body.path("reasoning_effort").textValue())
                        assertEquals(request.maxTokens, it.body["max_completion_tokens"].asInt())
                        assertEquals(if (expected == "router") 1200L else settings.requestTimeoutMillis, it.timeout)
                        if (request.isSummarization) assertEquals(0.9, it.body["top_p"].asDouble())
                        assertTrue(!it.body.has("provider"))
                    }
                }
                assertEquals(1, fixture.credentialResolver.calls.get())
            }
        }
    }

    @Test
    fun `named summaries sharing a built in ID keep their own reasoning defaults`() {
        val upstream = LLMModel.OpenAIGpt5Mini.alias
        for (parameters in listOf("""{"reasoning_effort":"high"}""", "{}")) {
            val json = NAMED_LLM_CONFIG
                .replace("shared-model", upstream)
                .replace("\"connection\":\"router\"", "\"connection\":\"router\",\"parameters\":$parameters")
                .replace("\"subagentModels\":", "\"reasoningEfforts\":{\"$upstream\":\"low\"},\"subagentModels\":")
            withNamedLlmConfig(json) { source ->
                runTest {
                    val requests = mutableListOf<CapturedRequest>()
                    val config = source.loadNamedModels()
                    val settings = BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, source, config)
                    facadeFixture(settingsProvider = settings, llmConfig = config, providerApiOverride = null,
                        client = recordingClient(requests)).use { fixture ->
                        for (explicitEffort in listOf(null, "medium")) {
                            val request = chat("tv-agent").copy(reasoningEffort = explicitEffort)
                            assertIs<LLMResponse.Chat.Ok>(fixture.api.message(request))
                            assertTrue(fixture.api.messageStream(request).toList().any { it is LLMResponse.Chat.Ok })
                            assertIs<LLMResponse.Chat.Ok>(fixture.api.message(
                                request.copy(model = LLMModel.OpenAIGpt52.alias, isSummarization = true),
                            ))
                            val expected = explicitEffort ?: restJsonMapper.readTree(parameters)["reasoning_effort"]?.textValue()
                            requests.takeLast(3).forEach { outbound ->
                                assertEquals("https://router.test/v1/chat/completions", outbound.url)
                                assertEquals("Bearer router-secret", outbound.authorization)
                                assertEquals(upstream, outbound.body["model"].asText())
                                assertEquals(expected, outbound.body.path("reasoning_effort").textValue())
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `custom selectors use host model resolution while raw IDs are never rewritten`() = runTest {
        val requests = mutableListOf<CapturedRequest>()
        val settings = LlmSettingsStub().apply { gigaModel = LLMModel.OpenAIGpt52 }
        facadeFixture(settingsProvider = settings, providerApiOverride = null, client = recordingClient(requests)).use { fixture ->
            val request = chat(LLMModel.OpenAICompatibleCustom.alias)
            fixture.api.message(request)
            fixture.api.message(request.copy(provider = LlmProvider.OPENAI))
            settings.openaiModel = " Deployment/ID "
            fixture.api.message(request)
            assertEquals(
                listOf(request.model, request.model, "Deployment/ID"),
                requests.map { it.body["model"].asText() },
            )
        }
    }

    @Test
    fun `dedicated summarization resolves its model endpoint and credentials before dispatch`() = runTest {
        val requests = mutableListOf<CapturedRequest>()
        val settings = LlmSettingsStub().apply {
            openaiSummarizationModel = "Summary/Deployment"
            openaiSummarizationBaseUrl = "https://summary.test/v1"
            openaiSummarizationApiKey = "summary-key"
            openaiSummarizationParameters = """{"model":"ignored","max_tokens":512,"max_completion_tokens":512}"""
        }
        facadeFixture(settingsProvider = settings, providerApiOverride = null, client = recordingClient(requests)).use { fixture ->
            val request = chat("Parent/Deployment").copy(provider = LlmProvider.ANTHROPIC, isSummarization = true, maxTokens = 1024)
            assertIs<LLMResponse.Chat.Ok>(fixture.api.message(request))
            val outbound = requests.single()
            assertEquals("https://summary.test/v1/chat/completions", outbound.url)
            assertEquals("Bearer summary-key", outbound.authorization)
            assertEquals("Summary/Deployment", outbound.body["model"].asText())
            assertEquals(1024, outbound.body["max_completion_tokens"].asInt())
            assertFalse(outbound.body.has("max_tokens"))
            assertEquals(0, fixture.credentialResolver.calls.get())
            assertEquals(usage(1, 1, 2, 0), fixture.api.cumulativeUsage())
            assertEquals(1.0, fixture.metrics.registry.get("souz.llm.requests")
                .tags("provider", "openai", "model", "other", "outcome", "success").counter().count())
        }
    }

    @Test
    fun `dedicated summaries apply the selected model effort default and preserve explicit effort`() = runTest {
        val requests = mutableListOf<CapturedRequest>()
        val settings = LlmSettingsStub().apply {
            openaiSummarizationBaseUrl = "https://summary.test/v1"
            openaiSummarizationApiKey = "summary-key"
        }
        val config = NamedLlmConfig(reasoningEfforts = mapOf(
            LLMModel.OpenAIGpt52.alias to "minimal",
            LLMModel.OpenAIGpt5Mini.alias to "low",
        ))
        facadeFixture(settingsProvider = settings, llmConfig = config, providerApiOverride = null, client = recordingClient(requests)).use { fixture ->
            for ((model, explicitEffort, expectedEffort) in listOf(
                Triple(LLMModel.OpenAIGpt5Mini.alias, null, "low"),
                Triple(LLMModel.OpenAIGpt5Mini.alias, "high", "high"),
                Triple(LLMModel.OpenAIGpt52.alias, null, "minimal"),
                Triple("Summary/Deployment", null, null),
                Triple("Summary/Deployment", "high", "high"),
            )) {
                settings.openaiSummarizationModel = model
                val request = chat(LLMModel.OpenAIGpt52.alias).copy(isSummarization = true, reasoningEffort = explicitEffort)
                assertIs<LLMResponse.Chat.Ok>(fixture.api.message(request))
                val outbound = requests.last()
                assertEquals(model, outbound.body["model"].asText())
                assertEquals(expectedEffort, outbound.body.path("reasoning_effort").textValue(), "$model explicit=$explicitEffort")
            }
        }
    }

    @Test
    fun `routes every supported chat provider and caches each adapter`() = runTest {
        val providerCalls = mutableListOf<LlmProvider>()
        val efforts = mutableListOf<String?>()
        val defaults = mapOf(LLMModel.OpenAIGpt52.alias to "low", LLMModel.CodexGpt56Sol.alias to "minimal")
        val adapterCreations = mutableMapOf<LlmProvider, Int>()
        val providerApis = LlmProvider.entries.associateWith { provider ->
            StubChatApi(
                message = { body ->
                    providerCalls += provider
                    efforts += body.reasoningEffort
                    ok(model = body.model)
                },
                stream = { body ->
                    providerCalls += provider
                    efforts += body.reasoningEffort
                    flowOf(ok(model = body.model))
                },
            )
        }
        facadeFixture(
            llmConfig = NamedLlmConfig(reasoningEfforts = defaults),
            providerApiOverride = { provider ->
                adapterCreations[provider] = adapterCreations.getOrDefault(provider, 0) + 1
                providerApis.getValue(provider)
            }
        ).use { fixture ->
            val models = listOf(
                LLMModel.QwenMax,
                LLMModel.AiTunnelGpt54Mini,
                LLMModel.AnthropicSonnet45,
                LLMModel.OpenAIGpt52,
                LLMModel.LocalQwen3_4B_Instruct_2507,
                LLMModel.CodexGpt56Sol,
            )

            models.forEach { model ->
                assertIs<LLMResponse.Chat.Ok>(fixture.api.message(chat(model.alias)))
                assertIs<LLMResponse.Chat.Ok>(fixture.api.messageStream(chat(model.name)).toList().single()).also {
                    assertEquals(model.alias, it.model)
                }
            }

            assertEquals(models.map { it.provider }.flatMap { listOf(it, it) }, providerCalls)
            assertEquals(models.flatMap { listOf(defaults[it.alias], defaults[it.alias]) }, efforts)
            for (model in defaults.keys) {
                fixture.api.message(chat(model).copy(reasoningEffort = "high"))
                fixture.api.messageStream(chat(model).copy(reasoningEffort = "high")).toList()
                assertEquals(listOf("high", "high"), efforts.takeLast(2))
            }
            fixture.api.message(chat("raw-model").copy(provider = LlmProvider.OPENAI))
            assertEquals(null, efforts.last())
            assertEquals(models.associate { it.provider to 1 }, adapterCreations)
            assertEquals(0, fixture.credentialResolver.calls.get())
        }
    }

    @Test
    fun `rejects unavailable chat routes with the same unary and streaming errors before creating an adapter`() = runTest {
        val overrideCalls = AtomicInteger()
        facadeFixture(
            providerApiOverride = {
                overrideCalls.incrementAndGet()
                StubChatApi()
            }
        ).use { fixture ->
            listOf(
                chat(LLMModel.Max.alias) to "provider GIGA is unsupported",
                chat("Custom/Deployment").copy(provider = LlmProvider.GIGA) to "provider GIGA is unsupported",
                chat(" not-a-model ") to "not-a-model",
                chat("   ") to "",
            ).forEach { (request, description) ->
                val expected = LLMResponse.Chat.Error(-1, "Unsupported backend chat model: $description.")
                assertEquals(expected, fixture.api.message(request))
                assertEquals(listOf(expected), fixture.api.messageStream(request).toList())
            }
            assertEquals(0, overrideCalls.get())
            assertEquals(0, fixture.credentialResolver.calls.get())
        }
    }

    @Test
    fun `resolves one credential once across concurrent callers`() = runTest {
        val resolver = CountingCredentialResolver(value = "openai-key", delayMs = 10)
        facadeFixture(credentialResolver = resolver).use { fixture ->
            val credentials = coroutineScope {
                List(2) {
                    async { fixture.api.credentialFor(LlmProvider.OPENAI) }
                }.awaitAll()
            }

            assertEquals(listOf("openai-key", "openai-key"), credentials)
            assertEquals(1, resolver.calls.get())
        }
    }

    @Test
    fun `caches a missing credential resolution outcome`() = runTest {
        val resolver = CountingCredentialResolver(value = null)
        facadeFixture(credentialResolver = resolver).use { fixture ->
            val failures = coroutineScope {
                List(2) {
                    async {
                        runCatching { fixture.api.credentialFor(LlmProvider.OPENAI) }
                            .exceptionOrNull()
                    }
                }.awaitAll()
            }

            assertTrue(failures.all { it is IllegalStateException })
            assertEquals(1, resolver.calls.get())
        }
    }

    @Test
    fun `routes default and explicit embeddings while rejecting unsupported providers`() = runTest {
        val embeddingRequests = mutableListOf<Pair<LlmProvider, String>>()
        val providerApis = LlmProvider.entries.associateWith { provider ->
            StubChatApi(
                embeddings = { body ->
                    embeddingRequests += provider to body.model
                    LLMResponse.Embeddings.Ok(emptyList(), body.model, "list")
                }
            )
        }
        val settings = LlmSettingsStub().apply {
            embeddingsModel = EmbeddingsModel.OpenAITextEmbedding3Small
        }
        facadeFixture(
            settingsProvider = settings,
            providerApiOverride = providerApis::getValue,
        ).use { fixture ->
            assertIs<LLMResponse.Embeddings.Ok>(
                fixture.api.embeddings(embeddings("  embeddings  "))
            )
            assertIs<LLMResponse.Embeddings.Ok>(
                fixture.api.embeddings(embeddings(EmbeddingsModel.QwenEmbeddings.alias))
            )
            assertEquals(
                listOf(
                    LlmProvider.OPENAI to EmbeddingsModel.OpenAITextEmbedding3Small.alias,
                    LlmProvider.QWEN to EmbeddingsModel.QwenEmbeddings.alias,
                ),
                embeddingRequests,
            )

            settings.embeddingsModel = EmbeddingsModel.GigaEmbeddings
            assertIs<LLMResponse.Embeddings.Error>(fixture.api.embeddings(embeddings("Embeddings")))
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `ordinary provider calls queue across executions and release after cancellation cleanup`() = runTest {
        for (kind in listOf("chat", "stream", "embeddings", "upload", "image")) {
            for (perUser in listOf(false, true)) {
                val quotas = ExecutionQuotaManager(BackendLlmLimits(
                    perUserConcurrentExecutions = if (perUser) 1 else 4,
                    globalProviderConcurrency = if (perUser) 4 else 1,
                ))
                val entered = CompletableDeferred<Unit>()
                val cleanupStarted = CompletableDeferred<Unit>()
                val releaseCleanup = CompletableDeferred<Unit>()
                var attempts = 0
                suspend fun holdFirst() {
                    attempts++
                    if (attempts == 1) {
                        entered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                cleanupStarted.complete(Unit)
                                releaseCleanup.await()
                            }
                        }
                    }
                }
                val provider = StubChatApi(
                    message = { body -> holdFirst(); ok(body.model) },
                    stream = { body -> flow { holdFirst(); emit(ok(body.model)) } },
                    embeddings = { body -> holdFirst(); LLMResponse.Embeddings.Ok(emptyList(), body.model, "list") },
                    upload = { file -> holdFirst(); LLMResponse.UploadFile(0, 0, file.name, "id", "file", "vision", "private") },
                )
                facadeFixture(settingsProvider = LlmSettingsStub().apply { gigaModel = LLMModel.OpenAIGpt52 },
                    executionQuotas = quotas, providerApiOverride = { provider }).use { first ->
                    facadeFixture(settingsProvider = LlmSettingsStub().apply { gigaModel = LLMModel.OpenAIGpt52 },
                        userId = if (perUser) "user-a" else "user-b", executionQuotas = quotas,
                        providerApiOverride = { provider }).use { second ->
                        suspend fun call(fixture: FacadeFixture) {
                            val request = chat("test").copy(provider = LlmProvider.OPENAI)
                            when (kind) {
                                "chat" -> fixture.api.message(request)
                                "stream" -> fixture.api.messageStream(request).toList()
                                "embeddings" -> fixture.api.embeddings(embeddings(EmbeddingsModel.OpenAITextEmbedding3Small.name))
                                "upload" -> fixture.api.uploadFile(File("synthetic.png"))
                                "image" -> fixture.api.withProviderCall(LlmProvider.OPENAI) { holdFirst() }
                            }
                        }
                        val running = async { call(first) }
                        val waiting = async { call(second) }
                        try {
                            entered.await()
                            runCurrent()
                            assertFalse(waiting.isCompleted)
                            running.cancel()
                            cleanupStarted.await()
                            runCurrent()
                            assertFalse(waiting.isCompleted, "Capacity includes cancellation cleanup")
                            assertEquals(1, attempts)
                        } finally {
                            releaseCleanup.complete(Unit)
                            running.cancelAndJoin()
                        }
                        waiting.await()
                        assertEquals(2, attempts)
                    }
                }
            }
        }
    }

    @Test
    fun `ordinary retries and streams enforce shared request and token quotas before upstream calls`() = runTest {
        val rates = ExecutionQuotaManager(BackendLlmLimits(perUserRequestsPerMinute = 1))
        var attempts = 0
        val retrying = StubChatApi(message = { attempts++; LLMResponse.Chat.Error(429, "retry") })
        facadeFixture(executionQuotas = rates, providerApiOverride = { retrying },
            retryPolicy = BackendProviderRetryPolicy(max429Retries = 1)).use { fixture ->
            assertEquals("per_user_requests_per_minute_exceeded", assertFailsWith<QuotaExceededException> {
                fixture.api.message(chat("test").copy(provider = LlmProvider.OPENAI))
            }.code)
            assertEquals(1, attempts)
        }
        val tokens = ExecutionQuotaManager(BackendLlmLimits(perUserTokensPerMinute = 10))
        val streaming = StubChatApi(stream = { body -> flowOf(ok(body.model, usage(4, 1, 5, 0)), ok(body.model, usage(8, 2, 10, 0))) })
        facadeFixture(executionQuotas = tokens, providerApiOverride = { streaming }).use { first ->
            first.api.messageStream(chat("test").copy(provider = LlmProvider.OPENAI)).toList()
        }
        var secondCalls = 0
        facadeFixture(executionQuotas = tokens, providerApiOverride = {
            StubChatApi(message = { body -> secondCalls++; ok(body.model) })
        }).use { second ->
            assertEquals("per_user_token_quota_exceeded", assertFailsWith<QuotaExceededException> {
                second.api.message(chat("test").copy(provider = LlmProvider.OPENAI))
            }.code)
            assertEquals(0, secondCalls)
        }
        tokens.checkTokenQuota("user-b")
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `four children occupying shared capacity leave parent queued and cancellable until a slot opens`() = runTest {
        for (providerLimited in listOf(false, true)) {
            val quotas = ExecutionQuotaManager(BackendLlmLimits(
                perUserConcurrentExecutions = if (providerLimited) 8 else 4,
                globalProviderConcurrency = if (providerLimited) 4 else 8,
                perUserRequestsPerMinute = 5,
            ))
            val releases = List(4) { CompletableDeferred<Unit>() }
            var calls = 0
            var active = 0
            val provider = StubChatApi(message = { body ->
                val index = calls++
                active++
                assertTrue(active <= 4, "Shared concurrency limit exceeded")
                try {
                    if (index < 4) releases[index].await()
                    ok(body.model)
                } finally { active-- }
            })
            facadeFixture(executionQuotas = quotas, providerApiOverride = { provider }).use { fixture ->
                val request = chat("shared-parent-child-model").copy(provider = LlmProvider.OPENAI)
                val children = List(4) { async { fixture.api.message(request) } }
                runCurrent()
                assertEquals(4, active)
                val cancelled = async { fixture.api.message(request) }
                val parent = async { fixture.api.message(request) }
                runCurrent()
                assertFalse(parent.isCompleted, "Parent must queue instead of failing admission")
                assertEquals(4, calls, "Queued calls cannot reach provider or spend request quota")
                cancelled.cancelAndJoin()
                releases[0].complete(Unit)
                runCurrent()
                assertIs<LLMResponse.Chat.Ok>(parent.await())
                assertEquals(5, calls)
                assertFalse(children[1].isCompleted, "Parent resumes while other children remain active")
                releases.forEach { it.complete(Unit) }
                children.awaitAll()
                assertEquals(0, active)
            }
        }
    }

    @Test
    fun `stream deltas without usage skip quota work and final usage is still charged`() = runTest {
        var clockReads = 0
        val quotas = ExecutionQuotaManager(
            BackendLlmLimits(perUserTokensPerMinute = 10),
            now = { clockReads++; Instant.parse("2026-11-05T12:00:00Z") },
        )
        val provider = StubChatApi(stream = { body -> flow {
            val beforeChunks = clockReads
            repeat(10_000) { emit(ok(body.model)) }
            assertEquals(beforeChunks, clockReads, "Text and tool deltas must not update quota history.")
            emit(ok(body.model, usage(7, 3, 10, 0)))
            val afterUsage = clockReads
            emit(ok(body.model))
            emit(ok(body.model, usage(7, 3, 10, 0)))
            emit(ok(body.model, usage(2, 1, 3, 0)))
            assertEquals(afterUsage, clockReads, "Empty, repeated and decreasing snapshots have no new spend.")
        } })
        facadeFixture(executionQuotas = quotas, providerApiOverride = { provider }).use { fixture ->
            val chunks = fixture.api.messageStream(chat("test").copy(provider = LlmProvider.OPENAI)).toList()
            assertEquals(10_004, chunks.size)
            assertEquals(usage(7, 3, 10, 0), fixture.api.cumulativeUsage())
            assertEquals("per_user_token_quota_exceeded", assertFailsWith<QuotaExceededException> {
                fixture.api.message(chat("test").copy(provider = LlmProvider.OPENAI))
            }.code)
        }
    }

    @Test
    fun `hook input budgets count control JSON and all vision formats separately`() {
        fun request(text: String, images: List<String>) = LLMRequest.Chat(messages = images.map {
            LLMRequest.Message(LLMMessageRole.user, text, attachments = listOf(it))
        })
        val base64 = "A".repeat(4_666_644)
        val images = listOf("png", "jpeg", "webp").map { "data:image/$it;base64,$base64" }
        assertEquals(14_000_000, images.sumOf(String::length))
        val control = request("событие", listOf("file-reference"))
        val text = "событие" + "x".repeat(131_072 - postgresStorageMapper.writeValueAsBytes(control).size)
        HookLlmBudget.checkRequestSize(request("", images))
        HookLlmBudget.checkRequestSize(request(text, listOf("file-reference")))
        for (tooLarge in listOf(
            request("", listOf(images[1], images[1], images[2])), request(text + "я", listOf("file-reference")),
            request("", listOf("reference".padEnd(131_072, 'x'))),
            request("", listOf("data:image/png;base64," + "я".repeat(65_536))),
        )) {
            assertEquals("hook_llm_input_limit", assertFailsWith<BackendV1Exception> { HookLlmBudget.checkRequestSize(tooLarge) }.code)
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["chat", "stream", "embeddings", "upload"])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `hook provider calls hold capacity without charging queued calls and release it on cancellation`(kind: String) =
        runTest {
            PostgresDataSourceFactory.create(postgresAppConfig(newPostgresSchema("provider_permit")).postgres).use { db ->
                PostgresUserRepository(db).ensureUser("user-a")
                val store = HookStore(db, HookConfig(llmCallsPerEvent = 2))
                val hook = LoadedHook(HookDefinition(1, "permit-test", "user-a", auth = HookAuth("bearer", "a".repeat(64)), prompt = "Test"))
                val receiptId = store.accept(hook, "{}", null).receiptId
                store.update(receiptId, "running")
                val receipt = requireNotNull(store.find("user-a", receiptId))
                val quotas = ExecutionQuotaManager(BackendLlmLimits(globalProviderConcurrency = 1))
                val budget = HookLlmBudget(receipt, store)
                for (limit in listOf(512, 8192)) {
                    assertEquals(minOf(limit, 4096), budget.limitRequest(
                        chat("summary").copy(isSummarization = true, maxTokens = limit),
                    ).maxTokens)
                }
                val model = if (kind == "upload") LLMModel.AnthropicSonnet45 else LLMModel.OpenAIGpt52
                val entered = CompletableDeferred<Unit>()
                suspend fun holdPermit() {
                    if (entered.complete(Unit)) awaitCancellation()
                }
                val provider = StubChatApi(
                    message = { body -> holdPermit(); ok(body.model, usage(1, 1, 2, 0)) },
                    stream = { body -> flow { emit(ok(body.model, usage(1, 1, 2, 0))); holdPermit() } },
                    embeddings = { body -> holdPermit(); LLMResponse.Embeddings.Ok(emptyList(), body.model, "list") },
                    upload = { file ->
                        holdPermit()
                        LLMResponse.UploadFile(0, 0, file.name, "uploaded-image", "file", "vision", "private")
                    },
                )
                facadeFixture(
                    settingsProvider = LlmSettingsStub().apply { gigaModel = model },
                    providerApiOverride = { assertEquals(model.provider, it); provider },
                    hookBudget = budget,
                    executionQuotas = quotas,
                ).use { fixture ->
                    suspend fun call() {
                        val request = chat("test-model").copy(provider = LlmProvider.OPENAI)
                        when (kind) {
                            "chat" -> assertIs<LLMResponse.Chat.Ok>(fixture.api.message(request))
                            "stream" -> assertIs<LLMResponse.Chat.Ok>(fixture.api.messageStream(request).toList().single())
                            "embeddings" -> assertIs<LLMResponse.Embeddings.Ok>(fixture.api.embeddings(embeddings(EmbeddingsModel.OpenAITextEmbedding3Small.name)))
                            "upload" -> assertEquals("uploaded-image", fixture.api.uploadFile(File("image.png")).id)
                            else -> error("Unknown provider call: $kind")
                        }
                    }
                    val running = async { call() }
                    try {
                        entered.await()
                        val queued = async { call() }
                        runCurrent()
                        assertFalse(queued.isCompleted)
                        queued.cancelAndJoin()
                        assertEquals(1, store.find("user-a", receiptId)?.llmCalls)
                    } finally {
                        running.cancelAndJoin()
                    }
                    call()
                    assertEquals(2, store.find("user-a", receiptId)?.llmCalls)
                    assertEquals("hook_execution_llm_limit", assertFailsWith<BackendV1Exception> { call() }.code)
                }
            }
        }

    @Test
    fun `Codex retries the request following a completed tool once`() = runTest {
        for (streaming in listOf(false, true)) {
            val tool = RecordingTool()
            val requests = mutableListOf<JsonNode>()
            val http = HttpClient(MockEngine { request ->
                requests.add(restJsonMapper.readTree(request.body.toByteArray()))
                if (requests.size == 2) {
                    if (!streaming) return@MockEngine respond("busy", HttpStatusCode.ServiceUnavailable)
                    return@MockEngine respond("""data: {"type":"error","code":"server_is_overloaded"}""" + "\n\n")
                }
                val item = if (requests.size == 1) {
                    """{"type":"function_call","name":"Record","call_id":"call_1","arguments":"{}"}"""
                } else {
                    """{"type":"message","content":[{"type":"output_text","text":"done"}]}"""
                }
                respond("""data: {"type":"response.output_item.done","item":$item}""" + "\n\n" +
                    """data: {"type":"response.completed"}""" + "\n\n")
            }) { providerHttpClientDefaults() }
            val settings = LlmSettingsStub().apply {
                useStreaming = streaming
                codexCredentials = CodexCredentials("test-token", "refresh", "account", Long.MAX_VALUE)
            }
            facadeFixture(client = http, settingsProvider = settings, providerApiOverride = null,
                retryPolicy = BackendProviderRetryPolicy(max429Retries = 1)).use { fixture ->
                val context = AgentContext(input = "record", history = emptyList(), activeTools = listOf(tool.fn), systemPrompt = "Test",
                    settings = AgentSettings("test-model", LlmProvider.CODEX, 0f, AgentTools(listOf(tool))))
                assertEquals("done", ToolLoopGraphBasedAgent(fixture.api, settings).execute(context).output)
                assertEquals(1, tool.calls)
                assertEquals(3, requests.size)
                assertEquals("function_call_output", requests[1]["input"].last()["type"].asText())
                assertEquals(requests[1], requests[2])
            }
        }
    }

    @Test
    fun `429 and Codex 503 share one cancellable retry budget`() = runTest {
        for (streaming in listOf(false, true)) {
            val request = chat(LLMModel.CodexGpt61Sol.alias)
            val busy = LLMResponse.Chat.Error(503, "busy")
            var calls = 0
            fun failure() = if (++calls == 1) LLMResponse.Chat.Error(429, "retry") else busy
            facadeFixture(
                retryPolicy = BackendProviderRetryPolicy(max429Retries = 1, backoffBaseMs = 5),
                delayMillis = { wait ->
                    assertEquals(5L, wait)
                    delay(wait)
                },
                providerApiOverride = { StubChatApi(message = { failure() }, stream = { flowOf(failure()) }) },
            ).use { fixture ->
                suspend fun call() = if (streaming) fixture.api.messageStream(request).toList().single() else fixture.api.message(request)
                assertEquals(busy, call())
                assertEquals(2, calls)
                val pending = async { call() }
                testScheduler.runCurrent()
                assertFalse(pending.isCompleted)
                pending.cancelAndJoin()
                assertEquals(3, calls)
            }
        }
    }

    @Test
    fun `Codex 503 after a published stream result is delivered once`() = runTest {
        val model = LLMModel.CodexGpt61Sol.alias
        val partial = ok(model, usage(2, 1, 3, 0))
        val busy = LLMResponse.Chat.Error(503, "busy")
        facadeFixture(
            retryPolicy = BackendProviderRetryPolicy(max429Retries = 1),
            llmConfig = NamedLlmConfig(cascades = mapOf("pair" to listOf(model, "CodexGpt54"))),
            delayMillis = { error("Retried after output") },
            providerApiOverride = { StubChatApi(stream = { flowOf(partial, busy) }) },
        ).use { fixture ->
            assertEquals(listOf(partial, busy), fixture.api.messageStream(chat("pair")).toList())
            assertEquals(partial.usage, fixture.api.cumulativeUsage())
        }
    }

    @Test
    fun `stream retries preserve cumulative usage and propagate cancellation without buffering`() = runTest {
        var streamRequests = 0
        var completedUpstreamEmits = 0
        var upstreamCancelled = false
        val providerApi = StubChatApi(
            stream = { body ->
                streamRequests += 1
                if (streamRequests == 1) {
                    flowOf(LLMResponse.Chat.Error(429, "retry-after=1"))
                } else {
                    flow {
                        try {
                            for (tokens in listOf(
                                usage(2, 1, 3, 1), usage(0, 0, 0, 0), usage(1, 1, 2, 0),
                                usage(5, 3, 8, 2), usage(5, 3, 8, 2),
                            )) {
                                emit(ok(body.model, tokens))
                                completedUpstreamEmits += 1
                            }
                            awaitCancellation()
                        } finally {
                            upstreamCancelled = true
                        }
                    }
                }
            }
        )
        facadeFixture(
            retryPolicy = BackendProviderRetryPolicy(max429Retries = 1, backoffBaseMs = 1, backoffMaxMs = 1),
            providerApiOverride = { providerApi },
        ).use { fixture ->
            var collected = 0
            val failure = assertFailsWith<CancellationException> {
                fixture.api.messageStream(chat(LLMModel.QwenMax.alias)).collect { response ->
                    assertIs<LLMResponse.Chat.Ok>(response)
                    if (++collected == 5) throw CancellationException("stop")
                }
            }
            assertEquals(2, streamRequests)
            assertEquals(4, completedUpstreamEmits, "The facade consumed the upstream stream ahead of its collector.")
            assertTrue(upstreamCancelled)
            assertEquals("stop", failure.message)
            assertEquals(usage(5, 3, 8, 2), fixture.api.cumulativeUsage())
            val registry = fixture.metrics.registry
            val tags = arrayOf("provider", "qwen", "model", LLMModel.QwenMax.alias)
            assertEquals(1.0, registry.get("souz.llm.requests").tags(*tags, "outcome", "error").counter().count())
            assertEquals(1.0, registry.get("souz.llm.requests").tags(*tags, "outcome", "cancelled").counter().count())
            assertEquals(5.0, registry.get("souz.llm.tokens").tags(*tags, "direction", "input").counter().count())
        }
    }
}

private class RecordingTool : LLMToolSetup {
    var calls = 0
    override val fn = LLMRequest.Function("Record", "Record once", LLMRequest.Parameters("object", emptyMap()))
    override suspend fun invoke(functionCall: LLMResponse.FunctionCall): LLMRequest.Message {
        calls++
        return LLMRequest.Message(LLMMessageRole.function, "recorded", name = fn.name)
    }
}

private class FacadeFixture(
    val api: BackendExecutionLlmChatApi,
    val credentialResolver: CountingCredentialResolver,
    private val clients: ProviderHttpClients,
    val metrics: BackendMetrics,
) : AutoCloseable {
    override fun close() {
        clients.close()
        metrics.close()
    }
}

private data class CapturedRequest(
    val url: String,
    val authorization: String?,
    val body: JsonNode,
    val timeout: Long? = null,
)

private fun recordingClient(requests: MutableList<CapturedRequest>): HttpClient =
    HttpClient(
        MockEngine { request ->
            requests += CapturedRequest(
                url = request.url.toString(),
                authorization = request.headers[HttpHeaders.Authorization],
                body = restJsonMapper.readTree(request.body.toByteArray()),
                timeout = request.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis,
            )
            val stream = requests.last().body["stream"]?.asBoolean() == true
            respond(
                content = if (stream) "data: $OPENAI_CHAT_RESPONSE\n\ndata: [DONE]\n\n" else OPENAI_CHAT_RESPONSE,
                headers = headersOf(HttpHeaders.ContentType, if (stream) "text/event-stream" else ContentType.Application.Json.toString()),
            )
        }
    ) {
        providerHttpClientDefaults()
    }

private fun facadeFixture(
    userId: String = "user-a",
    llmConfig: NamedLlmConfig = NamedLlmConfig(),
    settingsProvider: SettingsProvider = LlmSettingsStub(),
    credentialResolver: CountingCredentialResolver = CountingCredentialResolver("test-key"),
    retryPolicy: BackendProviderRetryPolicy = BackendProviderRetryPolicy(max429Retries = 0),
    initialUsage: LLMResponse.Usage = usage(0, 0, 0, 0),
    delayMillis: suspend (Long) -> Unit = {},
    providerApiOverride: ((LlmProvider) -> LLMChatAPI)? = { StubChatApi() },
    hookBudget: HookLlmBudget? = null,
    executionQuotas: ExecutionQuotaManager = ExecutionQuotaManager(BackendLlmLimits()),
    client: HttpClient = HttpClient(MockEngine { respondOk() }) {
        providerHttpClientDefaults()
    },
    failureMemory: ModelFailureMemory = ModelFailureMemory(),
    visionModel: String? = null,
    attachmentStorage: AttachmentStorage? = null,
): FacadeFixture {
    val clients = ProviderHttpClients(standard = client, openAi = client, mcp = client)
    val metrics = BackendMetrics()
    val api = BackendExecutionLlmChatApi(
        llmConfig = llmConfig,
        userId = userId,
        executionQuotas = executionQuotas,
        settingsProvider = settingsProvider,
        credentialResolver = credentialResolver,
        retryPolicy = retryPolicy,
        httpClients = clients,
        localChatApi = mockk<LocalChatAPI>(relaxed = true),
        codexOAuthService = CodexOAuthService(settingsProvider, client),
        initialUsage = initialUsage,
        delayMillis = delayMillis,
        providerApiOverride = providerApiOverride,
        hookBudget = hookBudget,
        metrics = metrics,
        failureMemory = failureMemory,
        visionModel = visionModel,
        attachmentStorage = attachmentStorage,
    )
    return FacadeFixture(api, credentialResolver, clients, metrics)
}

private class CountingCredentialResolver(
    private val value: String?,
    private val delayMs: Long = 0,
) : ProviderCredentialResolver {
    val calls = AtomicInteger()

    override suspend fun resolve(userId: String, provider: LlmProvider): ResolvedProviderCredential? {
        calls.incrementAndGet()
        if (delayMs > 0) delay(delayMs.milliseconds)
        return value?.let {
            ResolvedProviderCredential(provider, it, CredentialSource.USER_MANAGED)
        }
    }
}

private class StubChatApi(
    private val message: suspend (LLMRequest.Chat) -> LLMResponse.Chat = { ok(it.model) },
    private val stream: suspend (LLMRequest.Chat) -> Flow<LLMResponse.Chat> = { flowOf(ok(it.model)) },
    private val embeddings: suspend (LLMRequest.Embeddings) -> LLMResponse.Embeddings = {
        LLMResponse.Embeddings.Ok(emptyList(), it.model, "list")
    },
    private val upload: suspend (File) -> LLMResponse.UploadFile = { error("not used") },
) : LLMChatAPI {
    override suspend fun message(body: LLMRequest.Chat): LLMResponse.Chat = message.invoke(body)

    override suspend fun messageStream(body: LLMRequest.Chat): Flow<LLMResponse.Chat> = stream.invoke(body)

    override suspend fun embeddings(body: LLMRequest.Embeddings): LLMResponse.Embeddings =
        embeddings.invoke(body)

    override suspend fun uploadFile(file: File): LLMResponse.UploadFile = upload(file)

    override suspend fun downloadFile(fileId: String): String = error("not used")

    override suspend fun balance(): LLMResponse.Balance = error("not used")
}

private fun chat(model: String): LLMRequest.Chat = LLMRequest.Chat(
    model = model,
    messages = listOf(LLMRequest.Message(LLMMessageRole.user, "hello")),
)

private fun embeddings(model: String): LLMRequest.Embeddings =
    LLMRequest.Embeddings(model = model, input = listOf("hello"))

private fun ok(
    model: String,
    usage: LLMResponse.Usage = usage(0, 0, 0, 0),
): LLMResponse.Chat.Ok = LLMResponse.Chat.Ok(
    choices = emptyList(),
    created = 0,
    model = model,
    usage = usage,
)

private fun usage(
    prompt: Int,
    completion: Int,
    total: Int,
    precached: Int,
): LLMResponse.Usage = LLMResponse.Usage(prompt, completion, total, precached)

private const val OPENAI_CHAT_RESPONSE =
    """{"choices":[],"created":0,"model":"provider-summary-model",""" +
        """"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""
