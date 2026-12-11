package ru.souz.backend.attachments

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.restJsonMapper

internal enum class Transcription { CACHED, AUTOMATIC, EXPLICIT }

/** A speculative model or a superseded request can stop waiting without cancelling the turn's transcription. */
internal class VoiceAttachmentInput(
    private val turn: CoroutineScope,
    history: List<LLMRequest.Message>,
    private val transcript: suspend (String, Transcription) -> String?,
) {
    private val previousFiles = history.flatMap { it.files }.mapTo(hashSetOf()) { it.fileId }
    private val pending = mutableMapOf<String, Deferred<String>>()
    private val mutex = Mutex()

    suspend fun prepare(request: LLMRequest.Chat): LLMRequest.Chat {
        if (request.messages.all { it.files.isEmpty() }) return request
        val current = request.messages.indexOfLast { it.role == LLMMessageRole.user }
        return request.copy(messages = request.messages.mapIndexed { index, message ->
            if (message.role != LLMMessageRole.user) return@mapIndexed message
            val audio = message.files.filter { it.mimeType.startsWith("audio/") }
            if (audio.isEmpty()) return@mapIndexed message
            val notes = audio.map { file ->
                if (request.isSummarization || index != current && file.fileId in previousFiles) {
                    note(file.fileId, Transcription.CACHED)
                } else automatic(file.fileId)
            }
            message.copy(content = (listOf(message.content) + notes).joinToString("\n"))
        })
    }

    private suspend fun automatic(id: String): String = mutex.withLock {
        pending.getOrPut(id) {
            turn.async(Dispatchers.IO) {
                try {
                    note(id, Transcription.AUTOMATIC)
                } finally {
                    mutex.withLock { pending.remove(id) }
                }
            }
        }
    }.await()

    private suspend fun note(id: String, mode: Transcription): String {
        val result = try {
            val text = transcript(id, mode)
            if (text == null) mapOf("status" to "no_saved_transcript") else mapOf("transcript" to text)
        } catch (error: AttachmentException) {
            mapOf("error" to error.code, "status" to "Transcription unavailable. Do not infer the audio contents.")
        }
        return restJsonMapper.writeValueAsString(result + ("fileId" to id))
    }
}
