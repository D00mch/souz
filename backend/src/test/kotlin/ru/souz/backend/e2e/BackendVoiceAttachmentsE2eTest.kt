package ru.souz.backend.e2e

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.get
import io.ktor.http.*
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
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.storage.postgres.SharedPostgresContainer
import ru.souz.llms.*
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.http.providerHttpClientDefaults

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
                    assertTrue(result.replyFiles.isEmpty())
                    skill("AttachFileToReply", mapOf("fileId" to result.files.single().fileId, "presentation" to "voice"))
                }
                else -> reply(request, "done")
            }
        }
        val openAi = HttpClient(MockEngine { error("Orion must use the standard transport") })
        backendE2eTest("voice_reply", attachments = config, llm = llm,
            providerClients = ProviderHttpClients(http, openAi, mcp = http)) {
            val user = UUID.randomUUID().toString()
            val chat = UUID.fromString(createPublicChat(user))
            val input = backend.attachmentStorage.save(user, "input", "speech.ogg", opus.inputStream())
            val execution = backend.dependencies.executionService.executeChatTurn(user, chat, "keep my caption",
                attachments = listOf(input.toContent(FilePresentation.voice))).execution
            backend.awaitExecution(execution.id)
            val messages = client.get(BackendHttpRoutes.chatMessages(chat.toString())) { trusted(user) }.jsonBody()["items"]
            val selected = messages.last()["attachments"].single()
            assertEquals("voice", selected["presentation"].asText())
            val meta = ToolInvocationMeta(user, chat.toString(), execution.id.toString())
            val voice = backend.attachmentVoice
            assertEquals(selected["fileId"].asText(), voice.synthesize(meta, "hello").fileId)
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
    fun `file only speech is normalized in Docker and explicit transcription reuses the owned result`() {
        assumeTrue(System.getenv("SOUZ_TEST_DOCKER") == "1", "Build the runtime sandbox image and enable its integration tests")
        // 12,288 stereo frames at 48 kHz with a 605-second timestamp gap after frame 4,096.
        val speech = checkNotNull(javaClass.getResource("/attachments/stereo-gap.m4a")).readBytes()
        val receivedFrames = mutableListOf<Long>()
        val http = HttpClient(MockEngine { request ->
            assertEquals(AttachmentVoiceConfig.DEFAULT_ENDPOINT, request.url.toString())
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
            if (receivedFrames.size == 2) return@MockEngine respond("", HttpStatusCode.ServiceUnavailable)
            respond("""{"text":"spoken words"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { providerHttpClientDefaults() }
        val config = AttachmentMinio.config(voice = AttachmentVoiceConfig(sttKey = "speech-key"), maxFileBytes = 1024)
        val standard = HttpClient(MockEngine { error("STT must use the OpenAI trust profile") })
        val root = Files.createTempDirectory(Path.of("build"), "voice-sandbox-").toRealPath()
        try {
            backendE2eTest("voice_input", attachments = config, providerClients = ProviderHttpClients(standard, http, mcp = standard),
                sandboxFactory = dockerSandboxes(root) {
                    fail("Voice input must not create a persistent owner sandbox")
                }) {
                val user = UUID.randomUUID().toString()
                val chat = UUID.fromString(createPublicChat(user))
                val upload = AttachmentMinio.upload(config, user, "speech.m4a", speech)
                val executionId = withPublicSocket(chat.toString()) { socket ->
                    socket.send(Frame.Text(attachmentFrame(chat.toString(), user, "speech", listOf(upload.objectKey),
                        name = upload.name, presentation = "voice")))
                    val ack = readJson(socket)
                    assertEquals("accepted", ack["status"].asText())
                    ack["thread"]["id"].asText()
                }
                backend.awaitExecution(UUID.fromString(executionId))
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
                assertEquals(listOf(4096L), receivedFrames)
                val next = backend.attachmentStorage.save(user, "next", "next.ogg", opus.inputStream())
                val retry = backend.dependencies.executionService.executeChatTurn(user, chat, "caption",
                    attachments = listOf(next.toContent())).execution
                backend.awaitExecution(retry.id)
                val caption = llm.requests.last().messages.last { it.role == LLMMessageRole.user }.content
                assertContains(caption, "caption")
                assertContains(caption, "attachment_media_http_503")
                assertEquals("spoken words", backend.attachmentVoice.transcribe(meta.copy(requestId = retry.id.toString()), next.id.toString()))
                assertEquals(listOf(4096L, 1280L, 1280L), receivedFrames)
                repeat(2) {
                    val owner = UUID.randomUUID().toString()
                    val ownerChat = UUID.fromString(createPublicChat(owner))
                    val file = backend.attachmentStorage.save(owner, "input", "speech.ogg", opus.inputStream())
                    val turn = backend.dependencies.executionService.executeChatTurn(owner, ownerChat, "caption",
                        attachments = listOf(file.toContent())).execution
                    backend.awaitExecution(turn.id)
                    assertContains(llm.requests.last().messages.last { it.files.isNotEmpty() }.content, "spoken words")
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
