package ru.souz.backend.attachments

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import ru.souz.llms.*

class VoiceAttachmentInputTest {
    @Test
    fun `routing and steering can cancel a waiter while execution cancellation stops STT`() = runTest {
        fun message(id: String) = LLMRequest.Message(LLMMessageRole.user, "", files = listOf(
            FileContent(id, "speech.ogg", "audio/ogg", 100, FilePresentation.voice),
        ))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val voice = VoiceAttachmentInput(backgroundScope, emptyList()) { id, mode ->
            assertEquals(Transcription.AUTOMATIC, mode)
            if (id == "first") {
                check(entered.complete(Unit)) { "Duplicate STT request" }
                release.await()
                "first transcript"
            } else {
                next.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
        }
        val initial = LLMRequest.Chat(messages = listOf(message("first")))
        val speculative = async { voice.prepare(initial) }
        entered.await()
        speculative.cancelAndJoin()
        val followUp = initial.copy(messages = initial.messages + LLMRequest.Message(LLMMessageRole.user, "follow up"))
        val selected = async(start = CoroutineStart.UNDISPATCHED) { voice.prepare(followUp) }
        release.complete(Unit)
        assertContains(selected.await().messages.first().content, "first transcript")

        val last = async { voice.prepare(initial.copy(messages = listOf(message("last")))) }
        next.await()
        backgroundScope.cancel()
        assertFailsWith<CancellationException> { last.await() }
        stopped.await()
    }
}
