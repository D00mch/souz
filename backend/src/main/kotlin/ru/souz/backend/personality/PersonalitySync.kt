package ru.souz.backend.personality

import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.chat.repository.ChatRepository
import ru.souz.backend.client.LiveClientToolDispatcher
import ru.souz.backend.events.service.AgentEventService
import ru.souz.backend.settings.model.PersonalitySnapshot
import ru.souz.backend.settings.repository.UserSettingsRepository
import ru.souz.llms.restJsonMapper

internal const val PERSONALITY_SYNC_COMMAND = "prompt.personality.set"

internal class PersonalitySync(
    private val settings: UserSettingsRepository,
    private val chats: ChatRepository,
    private val events: AgentEventService,
    private val dispatcher: LiveClientToolDispatcher,
) {
    suspend fun connected(chat: Chat) {
        try {
            if (eligibleChannels(chat.userId, chat.id).none { it.id == chat.id }) return
            deliver(chat.userId, settings.personality(chat.userId), chat.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LoggerFactory.getLogger(javaClass).warn("Could not synchronize personality for chat {}", chat.id, failure)
        }
    }

    suspend fun deliver(userId: String, snapshot: PersonalitySnapshot, preferred: UUID?, execution: UUID? = null): String {
        val busyChannels = mutableSetOf<UUID>()
        repeat(3) { attempt ->
            if (attempt > 0) delay(attempt * 1_000L)
            try {
                val eligible = eligibleChannels(userId, preferred)
                // Retry another receiver after rejected publication; a lone busy receiver may recover.
                val chat = eligible.firstOrNull { it.id !in busyChannels } ?: eligible.firstOrNull() ?: return "skipped"
                val parameters = restJsonMapper.valueToTree<ObjectNode>(snapshot.parameters)
                chat.yourName?.let { parameters.put("your_name", it) }
                val reply = dispatcher.call(chat, PERSONALITY_SYNC_COMMAND,
                    mapOf("parameters" to parameters, "revision" to snapshot.revision),
                    Duration.ofSeconds(10), sourceExecution = execution,
                    threadId = execution ?: UUID.randomUUID(), bindToTurn = false)
                if (reply.error?.code == "client_tool_busy") busyChannels += chat.id
                if (reply.error?.code in permanentErrors) return "failed"
                if (reply.status != "succeeded") return@repeat
                val result = reply.result?.let { it["structuredContent"] ?: it } ?: return@repeat
                val revision = result.path("revision").takeIf { it.isIntegralNumber && it.canConvertToLong() }
                    ?.longValue() ?: return@repeat
                when (result.path("outcome").asText()) {
                    "applied", "unchanged" -> if (revision == snapshot.revision) return "synced"
                    "stale" -> if (revision > snapshot.revision) {
                        return if (revision == settings.personality(userId).revision) "superseded" else "conflict"
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Retry delivery of this committed snapshot, never the personality mutation.
            }
        }
        return "pending"
    }

    private suspend fun eligibleChannels(userId: String, preferred: UUID?): List<Chat> =
        chats.clientToolChannels(userId)
            .filter { (chat, tools) ->
                tools.any { it.name == PERSONALITY_SYNC_COMMAND } &&
                    (if (chat.clientIntegrationId != null) dispatcher.hasRoute(chat) else events.hasLiveSubscriber(userId, chat.id))
            }
            .map { it.chat }
            .sortedWith(compareBy({ it.id != preferred }, { it.id.toString() }))

    private val permanentErrors = setOf("personality_context_missing", "personality_invalid_arguments",
        "personality_revision_conflict", "personality_not_configured")
}
