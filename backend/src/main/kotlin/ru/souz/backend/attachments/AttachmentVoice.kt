package ru.souz.backend.attachments

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.readRemaining
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.readByteArray
import ru.souz.backend.crypto.sha256Hex
import ru.souz.backend.hooks.HookStore
import ru.souz.backend.hooks.budgetFor
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.llm.quota.ExecutionQuotaManager
import ru.souz.backend.llm.quota.QuotaExceededException
import ru.souz.llms.*
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.runtime.sandbox.RuntimeSandboxFactory

class AttachmentVoiceConfig(
    val sttKey: String? = null,
    val sttEndpoint: String = DEFAULT_ENDPOINT,
    val sttModel: String = DEFAULT_MODEL,
    val ttsEndpoint: String? = null,
    val ttsVoice: String = "joy",
) {
    init {
        require(sttModel.isNotBlank() && ttsVoice in setOf("joy", "sber", "afina", "eva")) { "Invalid attachment speech settings." }
        for (endpoint in listOfNotNull(sttEndpoint, ttsEndpoint)) {
            val uri = runCatching { URI(endpoint) }.getOrNull()
            require(uri != null && uri.scheme in setOf("http", "https") && uri.host != null &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) { "Invalid attachment speech endpoint." }
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gpt-4o-mini-transcribe"
        const val DEFAULT_ENDPOINT = "https://api.openai.com/v1/audio/transcriptions"
    }
}

internal class AttachmentVoice(
    private val config: AttachmentStorageConfig,
    private val storage: AttachmentStorage,
    private val workspace: PreparedAttachmentWorkspace,
    private val sandboxes: RuntimeSandboxFactory,
    private val clients: ProviderHttpClients,
    private val hooks: HookStore,
    private val quotas: ExecutionQuotaManager,
) {
    private val voice = config.voice
    private val sttRoute = restJsonMapper.writeValueAsBytes(listOf(voice.sttEndpoint, voice.sttModel)).sha256Hex()

    fun inputFor(turn: CoroutineScope, meta: ToolInvocationMeta, history: List<LLMRequest.Message>) =
        VoiceAttachmentInput(turn, history) { id, mode -> transcript(meta, id, mode) }

    suspend fun transcribe(meta: ToolInvocationMeta, fileId: String): String =
        checkNotNull(transcript(meta, fileId, Transcription.EXPLICIT))

    private suspend fun transcript(meta: ToolInvocationMeta, fileId: String, mode: Transcription): String? = safeVoice {
        val source = storage.get(meta.userId, attachmentId(fileId))
        if (!source.mimeType.startsWith("audio/")) throw AttachmentException("attachment_audio_required")
        val key = "transcript:${source.id}:$sttRoute"
        storage.find(meta.userId, key)?.let { return@safeVoice storage.read(it).decodeToString() }
        if (mode == Transcription.CACHED) return@safeVoice null
        val apiKey = voice.sttKey ?: throw AttachmentException("attachment_stt_unconfigured")
        if (source.sizeBytes > config.maxFileBytes) throw AttachmentException("attachment_too_large")
        quotas.withSpeechPermit(meta.userId) {
            val file = saveSpeech(meta, key, "$key:$mode", "transcript.txt", 1_000_000) {
                val wav = withSpeechSandbox(sandboxes, meta.userId) { sandbox ->
                    val prepared = workspace.prepare(source) { storage.read(source) }
                    speechWav(sandbox, prepared.path)
                }
                val bytes = post(clients.openAi, voice.sttEndpoint, 180_000, 1_000_000, setOf("application/json")) {
                    bearerAuth(apiKey)
                    setBody(MultiPartFormDataContent(formData {
                        append("model", voice.sttModel)
                        append("file", wav, Headers.build {
                            append(HttpHeaders.ContentType, "audio/wav")
                            append(HttpHeaders.ContentDisposition, "filename=\"speech.wav\"")
                        })
                    }))
                }
                val text = restJsonMapper.readTree(bytes)?.get("text")?.textValue()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw AttachmentException("attachment_transcript_empty")
                text.toByteArray()
            }
            storage.read(file).decodeToString()
        }
    }

    suspend fun synthesize(meta: ToolInvocationMeta, text: String): FileContent = safeVoice {
        val endpoint = voice.ttsEndpoint ?: throw AttachmentException("attachment_tts_unconfigured")
        if (text.isBlank() || text.length > 4000) throw AttachmentException("attachment_tts_text_limit")
        val body = restJsonMapper.writeValueAsBytes(mapOf(
            "model" to "orion-tts", "voice" to voice.ttsVoice, "input" to text, "response_format" to "opus",
        ))
        val fingerprint = "tts:${endpoint.sha256Hex()}:${body.sha256Hex()}"
        val key = "${meta.requestId ?: throw AttachmentException("attachment_execution_required")}:$fingerprint"
        storage.find(meta.userId, key)?.let { return@safeVoice it.toContent(FilePresentation.voice) }
        quotas.withSpeechPermit(meta.userId) {
            saveSpeech(meta, key, fingerprint, "voice.ogg", config.maxFileBytes) {
                val bytes = post(clients.standard, endpoint, 75_000, config.maxFileBytes, setOf("audio/ogg", "application/ogg", "audio/opus")) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                if (!isCompleteOpusStream(bytes)) throw AttachmentException("attachment_tts_invalid_audio")
                bytes
            }.toContent(FilePresentation.voice)
        }
    }

    private suspend fun saveSpeech(meta: ToolInvocationMeta, key: String, fingerprint: String, name: String,
        limit: Int, generate: suspend () -> ByteArray): StoredAttachment {
        val execution = meta.requestId ?: throw AttachmentException("attachment_execution_required")
        return storage.saveGeneratedSpeech(meta.userId, key, UUID.fromString(execution), fingerprint, name, limit) {
            hooks.budgetFor(meta.userId, meta.requestId)?.reserveCall()
            generate()
        }
    }

    private suspend fun post(
        client: HttpClient, endpoint: String, deadlineMs: Long, limit: Int, types: Set<String>,
        configure: HttpRequestBuilder.() -> Unit,
    ): ByteArray = client.preparePost(endpoint) {
        timeout { requestTimeoutMillis = deadlineMs }
        configure()
    }.execute { response ->
        if (!response.status.isSuccess()) throw AttachmentException("attachment_media_http_${response.status.value}")
        if (response.contentType()?.withoutParameters()?.toString()?.lowercase() !in types) {
            throw AttachmentException("attachment_media_invalid_type")
        }
        response.bodyAsChannel().readRemaining(limit + 1L).use { it.readByteArray() }.also {
            if (it.size > limit) throw AttachmentException("attachment_too_large")
        }
    }
}

private suspend fun <T> safeVoice(block: suspend () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: AttachmentException) {
    throw error
} catch (error: BackendV1Exception) {
    throw AttachmentException(error.code)
} catch (error: QuotaExceededException) {
    throw AttachmentException(error.code)
} catch (_: Exception) {
    throw AttachmentException("attachment_media_failed")
}
