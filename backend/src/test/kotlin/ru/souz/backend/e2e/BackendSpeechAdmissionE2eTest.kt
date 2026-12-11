package ru.souz.backend.e2e

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.time.Duration
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import ru.souz.backend.app.BackendLlmLimits
import ru.souz.backend.attachments.*
import ru.souz.backend.llm.quota.QuotaExceededException
import ru.souz.llms.LlmProvider
import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.runtime.GeneratedImage
import ru.souz.llms.runtime.ImageGenerationGateway
import ru.souz.llms.runtime.ImageSource

class BackendSpeechAdmissionE2eTest {
    private val opus = checkNotNull(javaClass.getResource("/attachments/stereo-silence.ogg")).readBytes()

    @Test
    fun `image admission leaves the transfer slot free for speech completion`() {
        for (perUser in listOf(true, false)) {
            val speechEntered = CompletableDeferred<Unit>()
            val releaseSpeech = CompletableDeferred<Unit>()
            val http = HttpClient(MockEngine {
                speechEntered.complete(Unit)
                releaseSpeech.await()
                respond(opus, headers = headersOf(HttpHeaders.ContentType, "audio/ogg"))
            })
            backendE2eTest("speech_image_admission",
                attachments = AttachmentMinio.config(maxConcurrentUploads = 1,
                    voice = AttachmentVoiceConfig(ttsEndpoint = "http://orion/speech")),
                llmLimits = BackendLlmLimits(perUserConcurrentExecutions = if (perUser) 1 else 4,
                    globalProviderConcurrency = if (perUser) 4 else 1),
                providerClients = ProviderHttpClients(http, http, mcp = http)) {
                val meta = speechMeta(UUID.randomUUID().toString())
                val imageMeta = if (perUser) meta else speechMeta(UUID.randomUUID().toString())
                coroutineScope {
                    val speech = async { backend.attachmentVoice.synthesize(meta, "hello") }
                    withTimeout(5_000) { speechEntered.await() }
                    val imageWaiting = CompletableDeferred<Unit>()
                    val image = async {
                        backend.imageGeneration.generate(imageMeta, "draw", emptyList(), "fixture",
                            ImageGenerationGateway {
                                imageWaiting.complete(Unit)
                                backend.executionQuotas.withExecutionPermit(imageMeta.userId) {
                                    backend.executionQuotas.withProviderPermit(LlmProvider.OPENAI) {
                                        GeneratedImage(ImageSource.read(attachmentPng), "OPENAI")
                                    }
                                }
                            })
                    }
                    try {
                        withTimeout(5_000) {
                            imageWaiting.await()
                            // The image is waiting on speech's owner/provider permit, after reserving its paid output.
                            assertFalse(image.isCompleted)
                            val probe = backend.attachmentStorage.save(meta.userId, "probe", "probe.txt", "probe".byteInputStream())
                            assertEquals("probe", backend.attachmentStorage.read(meta.userId, probe.id).decodeToString())
                            releaseSpeech.complete(Unit)
                            val audio = speech.await()
                            val pixels = image.await()
                            assertContentEquals(opus, backend.attachmentStorage.read(meta.userId, UUID.fromString(audio.fileId)))
                            assertContentEquals(attachmentPng, backend.attachmentStorage.read(imageMeta.userId, UUID.fromString(pixels.fileId)))
                        }
                    } finally {
                        releaseSpeech.complete(Unit)
                        speech.cancelAndJoin()
                        image.cancelAndJoin()
                    }
                }
            }
        }
    }

    @Test
    fun `owner and global output byte and count quotas reject both speech routes without spending the attempt`() {
        for (quota in listOf("owner bytes", "global bytes", "owner count", "global count")) {
            var calls = 0
            HttpClient(MockEngine {
                calls++
                respond(opus, headers = headersOf(HttpHeaders.ContentType, "audio/ogg"))
            }).use { http ->
                val config = AttachmentMinio.config(maxFileBytes = 1024,
                    maxOwnerBytes = if (quota == "owner bytes") opus.size + 1024L else Long.MAX_VALUE,
                    maxTotalBytes = if (quota == "global bytes") opus.size + 1024L else Long.MAX_VALUE,
                    maxOwnerFiles = if (quota == "owner count") 2 else 1000,
                    maxTotalFiles = if (quota == "global count") 2 else 1000,
                    voice = AttachmentVoiceConfig(sttKey = "fixture", ttsEndpoint = "http://orion/speech"))
                val clock = AttachmentClock()
                backendE2eTest("speech_storage_quota", attachments = config, clock = clock,
                    providerClients = ProviderHttpClients(http, http, mcp = http)) {
                    val user = UUID.randomUUID().toString()
                    backend.attachmentStorage.save(if (quota.startsWith("global")) "other" else user,
                        "filler", "filler.txt", "x".byteInputStream())
                    clock.now = clock.now.plus(Duration.ofDays(1))
                    val source = backend.attachmentStorage.save(user, "source", "source.ogg", opus.inputStream())
                    val meta = speechMeta(user)
                    assertAttachmentError("attachment_quota_exceeded") { backend.attachmentVoice.transcribe(meta, source.id.toString()) }
                    assertAttachmentError("attachment_quota_exceeded") { backend.attachmentVoice.synthesize(meta, "hello") }
                    assertEquals(0, calls, quota)
                    clock.now = clock.now.plus(ATTACHMENT_RETENTION).minus(Duration.ofHours(1))
                    assertEquals(1, backend.attachmentStorage.cleanup())
                    val saved = backend.attachmentVoice.synthesize(meta, "hello")
                    assertEquals(opus.size.toLong(), saved.sizeBytes)
                    assertEquals(saved, backend.attachmentVoice.synthesize(meta, "hello"))
                    assertEquals(1, calls, "Quota rejection must roll back the paid receipt")
                }
            }
        }
    }

    @Test
    fun `spent request and token budgets reject before sandbox resolution`() {
        for (quota in listOf("rate", "tokens")) {
            var calls = 0
            HttpClient(MockEngine { calls++; error("Admission must precede speech HTTP") }).use { http ->
                val config = AttachmentMinio.config(voice = AttachmentVoiceConfig(sttKey = "fixture"))
                backendE2eTest("speech_execution_quota", attachments = config,
                    llmLimits = BackendLlmLimits(perUserRequestsPerMinute = 100, perUserTokensPerMinute = 10_000),
                    providerClients = ProviderHttpClients(http, http, mcp = http)) {
                    val user = UUID.randomUUID().toString()
                    val meta = speechMeta(user)
                    val source = backend.attachmentStorage.save(user, "source", "source.ogg", opus.inputStream())
                    val manager = backend.executionQuotas
                    val code = if (quota == "rate") {
                        for (attempt in 0 until 100) {
                            try { manager.checkRequestRate(user) } catch (_: QuotaExceededException) { break }
                        }
                        "per_user_requests_per_minute_exceeded"
                    } else {
                        manager.recordTokenUsage(user, 10_000)
                        "per_user_token_quota_exceeded"
                    }
                    assertAttachmentError(code) { backend.attachmentVoice.transcribe(meta, source.id.toString()) }
                    assertEquals(0, calls)
                }
            }
        }
    }

    @Test
    fun `speech reservations preserve explicit retry and publish one transcript across competing executions`() {
        val config = AttachmentMinio.config(maxFileBytes = 1024, maxConcurrentUploads = 1)
        val clock = AttachmentClock()
        backendE2eTest("speech_cache", attachments = config, clock = clock) {
            val user = UUID.randomUUID().toString()
            val meta = speechMeta(user)
            val execution = UUID.fromString(meta.requestId)
            val storage = backend.attachmentStorage
            assertFailsWith<IllegalStateException> {
                storage.saveGeneratedSpeech(user, "transcript", execution, "automatic", "transcript.txt", 1024) { error("provider failure") }
            }
            assertAttachmentError("attachment_media_previously_attempted") {
                storage.saveGeneratedSpeech(user, "transcript", execution, "automatic", "transcript.txt", 1024) { fail("Failed attempts cannot replay") }
            }
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val first = async {
                    storage.saveGeneratedSpeech(user, "transcript", execution, "explicit", "transcript.txt", 1024) {
                        // Preparing audio must be able to read while the only transfer slot is free.
                        val input = storage.save(user, "input", "input.txt", "input".byteInputStream())
                        assertEquals("input", storage.read(user, input.id).decodeToString())
                        entered.complete(Unit)
                        release.await()
                        "losing transcript".toByteArray()
                    }
                }
                entered.await()
                val other = speechMeta(user)
                val winner = storage.saveGeneratedSpeech(user, "transcript", UUID.fromString(other.requestId),
                    "automatic", "transcript.txt", 1024) { "authoritative".toByteArray() }
                release.complete(Unit)
                assertEquals(winner, first.await())
                assertEquals("authoritative", storage.read(user, winner.id).decodeToString())
                assertEquals(winner, storage.find(user, "transcript"))
            }
            clock.now = clock.now.plus(ATTACHMENT_PENDING_LIFETIME)
            assertEquals(2, storage.cleanup(), "Failed and losing attempts retain managed reservations until cleanup")
            assertNotNull(storage.find(user, "transcript"))
            assertAttachmentError("attachment_media_previously_attempted") {
                storage.saveGeneratedSpeech(user, "transcript", execution, "automatic", "transcript.txt", 1024) { fail("Cleanup must preserve the paid receipt") }
            }
        }
    }
}

private suspend fun BackendE2eScope.speechMeta(user: String): ToolInvocationMeta {
    val chat = createPublicChat(user, requestId = UUID.randomUUID().toString())
    val execution = backend.dependencies.executionService.executeChatTurn(user, UUID.fromString(chat), "hello").execution
    backend.awaitExecution(execution.id)
    return ToolInvocationMeta(user, chat, execution.id.toString())
}
