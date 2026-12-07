package ru.souz.backend.storage.postgres

import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import ru.souz.backend.client.OrionDeliveryEvent
import ru.souz.backend.client.ClientError
import ru.souz.backend.events.model.ThreadCancelledPayload
import ru.souz.backend.events.model.ThreadCompletedPayload
import ru.souz.backend.client.ClientAttachment
import ru.souz.llms.restJsonMapper

internal data class OrionTurnBinding(
    val requestId: String,
    val deviceId: String,
    val integrationId: String,
    val chatId: UUID,
    val active: Boolean,
)
internal data class OrionDeliveryClaim(
    val event: OrionDeliveryEvent,
    val mode: String,
    val integrationId: String,
    val claimId: UUID,
    val attempts: Int,
)

internal class PostgresOrionDelivery(private val dataSource: DataSource) {
    suspend fun binding(threadId: UUID, observedAt: Instant): OrionTurnBinding? =
        readBinding(threadId, observedAt)?.takeIf { it.active }

    suspend fun toolBinding(chatId: UUID, threadId: UUID): OrionTurnBinding? =
        readBinding(threadId, null)?.takeIf { it.chatId == chatId }

    private suspend fun readBinding(threadId: UUID, observedAt: Instant?): OrionTurnBinding? = dataSource.read { connection ->
        connection.prepareStatement(
            """
            select d.request_id, e.latest_device_context->>'deviceId' as device_id, c.client_integration_id, e.chat_id,
                   e.status = 'running' and e.runtime_lease_until > clock_timestamp()
                       and d.destination_set_at <= coalesce(?, d.destination_set_at) as active
            from orion_turn_deliveries d
            join agent_executions e on e.id = d.thread_id
            join chats c on c.id = e.chat_id
            where d.thread_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setInstant(1, observedAt)
            statement.setObject(2, threadId)
            statement.executeQuery().use { rows ->
                if (!rows.next()) return@read null
                OrionTurnBinding(rows.getString(1), rows.getString(2), rows.getString(3),
                    rows.getObject(4, UUID::class.java), rows.getBoolean(5))
            }
        }
    }

    suspend fun result(userId: String, chatId: UUID, threadId: UUID): OrionDeliveryEvent? = dataSource.read { connection ->
        connection.prepareStatement(
            """
            $TERMINAL_SELECT
            where e.user_id = ? and e.chat_id = ? and e.id = ? and e.status in ('completed', 'failed', 'cancelled')
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, userId)
            statement.setObject(2, chatId)
            statement.setObject(3, threadId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toOrionEvent() else null }
        }
    }

    suspend fun claim(integrationIds: Set<String>): OrionDeliveryClaim? = dataSource.write { connection ->
        val claim = connection.prepareStatement(
            """
            $TERMINAL_SELECT
            where d.finished_at is null and d.next_attempt_at <= clock_timestamp()
              and e.status in ('completed', 'failed', 'cancelled')
              and c.client_integration_id = any (?)
            order by d.next_attempt_at
            limit 1 for update of d skip locked
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, connection.createArrayOf("text", integrationIds.toTypedArray()))
            statement.executeQuery().use { rows ->
                if (!rows.next()) return@write null
                OrionDeliveryClaim(
                    rows.toOrionEvent(), rows.getString("mode"), rows.getString("client_integration_id"),
                    UUID.randomUUID(), rows.getInt("attempts") + 1,
                )
            }
        }
        connection.prepareStatement(
            """
            update orion_turn_deliveries
            set claim_id = ?, attempts = ?, next_attempt_at = clock_timestamp() + interval '20 seconds'
            where thread_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, claim.claimId)
            statement.setInt(2, claim.attempts)
            statement.setObject(3, claim.event.threadId)
            statement.executeUpdate()
        }
        claim
    }

    suspend fun settle(claim: OrionDeliveryClaim, delayMillis: Long?) = dataSource.write { connection ->
        connection.prepareStatement(
            """
            update orion_turn_deliveries
            set claim_id = null,
                next_attempt_at = clock_timestamp() + ? * interval '1 millisecond',
                finished_at = case when ? then clock_timestamp() else null end
            where thread_id = ? and claim_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setLong(1, delayMillis ?: 0)
            statement.setBoolean(2, delayMillis == null)
            statement.setObject(3, claim.event.threadId)
            statement.setObject(4, claim.claimId)
            statement.executeUpdate()
        }
    }

    private fun ResultSet.toOrionEvent(): OrionDeliveryEvent {
        val threadId = getObject("thread_id", UUID::class.java)
        val status = getString("status")
        val payload = when (status) {
            "completed" -> {
                val attachments = getString("attachments")?.let {
                    restJsonMapper.readerForListOf(ClientAttachment::class.java).readValue<List<ClientAttachment>>(it)
                }.orEmpty()
                ThreadCompletedPayload(getString("content").orEmpty(), attachments)
            }
            "cancelled" -> ThreadCancelledPayload()
            else -> mapOf("error" to ClientError("internal_error", "The thread failed."))
        }
        return OrionDeliveryEvent(
            eventId = "$threadId:final",
            type = "thread.$status",
            chatId = getObject("chat_id", UUID::class.java),
            threadId = threadId,
            requestId = getString("request_id"),
            deviceId = getString("device_id"),
            payload = restJsonMapper.valueToTree(payload),
        )
    }

    private companion object {
        const val TERMINAL_SELECT = """
            select d.thread_id, d.request_id, d.mode, d.attempts, c.client_integration_id, e.chat_id, e.status,
                   e.latest_device_context->>'deviceId' as device_id,
                   m.content, m.metadata->>'clientReplyAttachments' as attachments
            from orion_turn_deliveries d
            join agent_executions e on e.id = d.thread_id
            join chats c on c.id = e.chat_id
            left join messages m on m.id = e.assistant_message_id
        """
    }
}
