package ru.souz.backend.e2e

import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.get
import io.ktor.http.*
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ktor.websocket.Frame
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.AudioFileFormat
import java.io.ByteArrayOutputStream
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import ru.souz.backend.attachments.*
import ru.souz.backend.hooks.*
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.storage.postgres.SharedPostgresContainer
import ru.souz.llms.*
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.http.providerHttpClientDefaults
import ru.souz.runtime.sandbox.DefaultRuntimeSandboxFactory
import ru.souz.runtime.sandbox.RuntimeSandboxModeResolver
import ru.souz.runtime.sandbox.docker.DockerRuntimeSandbox

class BackendVoiceAttachmentsE2eTest {
    // 80 ms of stereo 48 kHz silence encoded with libopus.
    private val opus = checkNotNull(javaClass.getResource("/attachments/stereo-silence.ogg")).readBytes()

    // Ktor times its application workflow independently of Testcontainers' cold start.
    @BeforeTest fun startPostgres() { check(SharedPostgresContainer.instance.isRunning) }

    @Test
    fun `unavailable speech preserves user input and Orion files require explicit selection`() {
        val entered = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            assertEquals(75_000L, request.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis)
            assertNull(request.headers[HttpHeaders.Authorization])
            val body = restJsonMapper.readTree(request.body.toByteArray())
            assertEquals("orion-tts", body["model"].asText())
            assertEquals("joy", body["voice"].asText())
            assertEquals("opus", body["response_format"].asText())
            val text = body["input"].asText()
            requests += text
            val bytes = when (text) {
                "truncated" -> opus.copyOf(opus.size - 1)
                "other codec" -> opus.clone().also { it[28] = 0 }
                "oversized" -> ByteArray(1025)
                "cancel" -> { entered.complete(Unit); awaitCancellation() }
                else -> opus
            }
            respond(bytes, headers = headersOf(HttpHeaders.ContentType, "audio/ogg"))
        }) { providerHttpClientDefaults() }
        val config = AttachmentMinio.config(voice = AttachmentVoiceConfig(ttsEndpoint = "http://orion/speech"), maxFileBytes = 1024)
        var phase = 0
        var generated = ""
        val llm = E2eLlmApi { request ->
            fun skill(name: String, args: Map<String, Any>) = toolCallReply(request, "RunSkillCommand",
                mapOf("skillId" to name, "arguments" to args))
            when (phase++) {
                0 -> {
                    val input = request.messages.last { it.role == LLMMessageRole.user }
                    assertContains(input.content, "keep my caption")
                    assertContains(input.content, "attachment_stt_unconfigured")
                    skill("SynthesizeVoice", mapOf("text" to "hello"))
                }
                1 -> {
                    val result = request.messages.last()
                    generated = result.files.single().fileId
                    assertTrue(result.replyFiles.isEmpty())
                    skill("AttachFileToReply", mapOf("fileId" to generated, "presentation" to "voice"))
                }
                else -> reply(request, "done")
            }
        }
        backendE2eTest("voice_reply", attachments = config, llm = llm,
            providerClients = ProviderHttpClients(http, http, mcp = http)) {
            val user = UUID.randomUUID().toString()
            val chat = UUID.fromString(createPublicChat(user))
            val input = backend.attachmentStorage.save(user, "input", "speech.ogg", opus.inputStream())
            val execution = backend.dependencies.executionService.executeChatTurn(user, chat, "keep my caption",
                attachments = listOf(input.toContent(FilePresentation.voice))).execution
            backend.awaitExecution(execution.id)
            val answer = client.get(BackendHttpRoutes.chatMessages(chat.toString())) { trusted(user) }.jsonBody()["items"].last()
            val file = answer["attachments"].single()
            assertEquals(generated, file["fileId"].asText())
            assertEquals("voice", file["presentation"].asText())
            val meta = ToolInvocationMeta(user, chat.toString(), execution.id.toString())
            val voice = backend.attachmentVoice
            assertEquals(generated, voice.synthesize(meta, "hello").fileId)
            assertContentEquals(opus, backend.attachmentStorage.read(user, UUID.fromString(generated)))
            for ((text, code) in listOf("truncated" to "attachment_tts_invalid_audio",
                "other codec" to "attachment_tts_invalid_audio", "oversized" to "attachment_too_large",
                "x".repeat(4001) to "attachment_tts_text_limit")) {
                assertEquals(code, assertFailsWith<AttachmentException> { voice.synthesize(meta, text) }.code)
            }
            coroutineScope {
                val operation = async { voice.synthesize(meta, "cancel") }
                withTimeout(5000) { entered.await() }
                operation.cancelAndJoin()
            }
            assertEquals("attachment_media_previously_attempted", assertFailsWith<AttachmentException> {
                voice.synthesize(meta, "cancel")
            }.code)
            assertEquals(listOf("hello", "truncated", "other codec", "oversized", "cancel"), requests)
        }
    }

    @Test
    fun `a hook that spent its last call on chat cannot contact Orion`() {
        val hookConfig = HookConfig(llmCallsPerEvent = 1)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var contactedOrion = false
        val http = HttpClient(MockEngine { contactedOrion = true; respondError(HttpStatusCode.BadRequest) })
        val llm = E2eLlmApi { request ->
            entered.complete(Unit)
            finish.await()
            reply(request, "done")
        }
        val config = AttachmentMinio.config(voice = AttachmentVoiceConfig(ttsEndpoint = "http://orion/speech"))
        backendE2eTest("voice_hook", attachments = config, llm = llm, hookConfig = hookConfig,
            providerClients = ProviderHttpClients(http, http, mcp = http)) {
            val user = UUID.randomUUID().toString()
            createPublicChat(user)
            val store = HookStore(backend.dataSource, hookConfig)
            val hook = LoadedHook(HookDefinition(1, "voice", user, auth = HookAuth("bearer", "a".repeat(64)), prompt = "Voice"))
            val id = store.accept(hook, "{}", null).receiptId
            store.update(id, "running")
            val chat = requireNotNull(store.find(user, id)).chatId
            backend.dependencies.executionService.executeChatTurn(user, chat, "Voice", executionId = id)
            try {
                withTimeout(10_000) { entered.await() }
                val meta = ToolInvocationMeta(user, chat.toString(), id.toString())
                assertEquals("hook_execution_llm_limit", assertFailsWith<AttachmentException> {
                    backend.attachmentVoice.synthesize(meta, "hello")
                }.code)
                assertFalse(contactedOrion)
                assertEquals(1, store.find(user, id)?.llmCalls)
            } finally {
                finish.complete(Unit)
                backend.awaitExecution(id)
            }
        }
    }

    @Test
    fun `file only speech is normalized in Docker and explicit transcription reuses the owned result`() {
        assumeTrue(System.getenv("SOUZ_TEST_DOCKER") == "1", "Build the runtime sandbox image and enable its integration tests")
        // 12,288 stereo frames at 48 kHz with a 605-second timestamp gap after frame 4,096.
        val speech = checkNotNull(javaClass.getResource("/attachments/stereo-gap.m4a")).readBytes()
        val receivedFrames = mutableListOf<Long>()
        var calls = 0
        var sttUnavailable = false
        val http = HttpClient(MockEngine { request ->
            calls++
            if (sttUnavailable) return@MockEngine respond("", HttpStatusCode.ServiceUnavailable)
            assertEquals(180_000L, request.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis)
            assertEquals("Bearer speech-key", request.headers[HttpHeaders.Authorization])
            val multipart = request.body.toByteArray()
            val parts = multipart.toString(Charsets.ISO_8859_1)
            assertContains(parts, "gpt-4o-mini-transcribe")
            val start = parts.indexOf("RIFF")
            assertTrue(start >= 0)
            AudioSystem.getAudioInputStream(multipart.inputStream(start, multipart.size - start)).use {
                assertEquals(16_000f, it.format.sampleRate)
                assertEquals(1, it.format.channels)
                assertEquals(16, it.format.sampleSizeInBits)
                assertEquals(AudioFormat.Encoding.PCM_SIGNED, it.format.encoding)
                receivedFrames += it.frameLength
            }
            respond("""{"text":"spoken words"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { providerHttpClientDefaults() }
        val config = AttachmentMinio.config(voice = AttachmentVoiceConfig(sttKey = "speech-key", sttEndpoint = "http://stt/transcribe"), maxFileBytes = 1024)
        val root = Files.createTempDirectory(Path.of("build"), "voice-sandbox-").toRealPath()
        var sandbox: DockerRuntimeSandbox? = null
        try {
            backendE2eTest("voice_input", attachments = config, providerClients = ProviderHttpClients(http, http, mcp = http),
                sandboxFactory = { settings ->
                    DefaultRuntimeSandboxFactory(settings, RuntimeSandboxModeResolver { "docker" }, dockerHostRoot = root,
                        preparedAttachmentsEnabled = true, dockerSandboxCreator = { scope, host, image, name, mount ->
                            DockerRuntimeSandbox(scope, host, image, name, preparedAttachments = mount, removeContainerOnClose = true)
                                .also { sandbox = it }
                        })
                }) {
                val user = UUID.randomUUID().toString()
                val chat = UUID.fromString(createPublicChat(user))
                val upload = AttachmentMinio.upload(config, user, "speech.m4a", speech)
                val frame = restJsonMapper.readTree(messageFrame(chat.toString(), user, "speech")) as ObjectNode
                val payload = frame["payload"] as ObjectNode
                payload.remove("content")
                payload.putArray("attachments").addObject().put("objectKey", upload.objectKey)
                    .put("name", upload.name).put("presentation", "voice")
                val executionId = withPublicSocket(chat.toString()) { socket ->
                    socket.send(Frame.Text(frame.toString()))
                    val ack = readJson(socket)
                    assertEquals("accepted", ack["status"].asText())
                    assertEquals("thread.status", readJson(socket)["type"].asText())
                    assertEquals("thread.completed", readJson(socket)["type"].asText())
                    ack["thread"]["id"].asText()
                }
                val input = llm.requests.first().messages.last { it.files.isNotEmpty() }
                assertContains(input.content, "spoken words")
                val meta = ToolInvocationMeta(user, chat.toString(), executionId)
                val tool = backend.attachmentVoice.transcriptionTool()
                val call = LLMResponse.FunctionCall(tool.fn.name, mapOf("fileId" to input.files.single().fileId))
                assertContains(tool.invoke(call, meta).content, "spoken words")
                assertContains(tool.invoke(call, meta.copy(userId = "foreign")).content, "attachment_not_found")
                // A one-Hz WAV represents 601 seconds in a small, valid file.
                val wav = ByteArrayOutputStream()
                AudioSystem.write(AudioInputStream(ByteArray(601).inputStream(), AudioFormat(1f, 8, 1, false, false), 601),
                    AudioFileFormat.Type.WAVE, wav)
                val long = backend.attachmentStorage.save(user, "long", "long.wav", wav.toByteArray().inputStream())
                assertEquals("attachment_audio_too_long", assertFailsWith<AttachmentException> {
                    backend.attachmentVoice.transcribe(meta, long.id.toString())
                }.code)
                assertEquals(1, calls)
                val next = backend.attachmentStorage.save(user, "next", "next.ogg", opus.inputStream())
                sttUnavailable = true
                val retry = backend.dependencies.executionService.executeChatTurn(user, chat, "caption",
                    attachments = listOf(next.toContent())).execution
                backend.awaitExecution(retry.id)
                val caption = llm.requests.last().messages.last { it.role == LLMMessageRole.user }.content
                assertContains(caption, "caption")
                assertContains(caption, "attachment_media_http_503")
                sttUnavailable = false
                assertEquals("spoken words", backend.attachmentVoice.transcribe(meta.copy(requestId = retry.id.toString()), next.id.toString()))
                assertEquals(3, calls)
                assertEquals(listOf(4096L, 1280L), receivedFrames)
            }
        } finally {
            sandbox?.close()
            root.toFile().deleteRecursively()
        }
    }
}
