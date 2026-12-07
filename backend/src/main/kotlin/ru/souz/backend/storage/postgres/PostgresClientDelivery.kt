package ru.souz.backend.storage.postgres

import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import ru.souz.backend.client.CLIENT_REPLY_ATTACHMENTS_METADATA_KEY
import ru.souz.backend.client.ClientDeliveryClaim
import ru.souz.backend.client.ClientDeliveryTarget
import ru.souz.backend.client.ClientRestEvent
import ru.souz.backend.client.ClientRestResult
import ru.souz.backend.client.ClientContractException
import ru.souz.backend.client.decodeClientReplyAttachments

internal class PostgresClientDelivery(private val dataSource: DataSource) {
    suspend fun activeTurn(threadId: UUID, at: Instant): ClientDeliveryTarget? = dataSource.read { connection ->
        connection.prepareStatement("""
            select e.chat_id, d.turn_id, c.client_integration_id
            from client_rest_deliveries d join agent_executions e on e.id = d.thread_id
            join chats c on c.id = e.chat_id
            where e.id = ? and e.status = 'running' and e.runtime_lease_until > now() and d.bound_at <= ?
        """.trimIndent()).use { statement ->
            statement.setObject(1, threadId)
            statement.setInstant(2, at)
            statement.executeQuery().use {
                if (!it.next()) null else ClientDeliveryTarget(it.getObject(1, UUID::class.java),
                    it.getObject(2, UUID::class.java), checkNotNull(it.getString(3)))
            }
        }
    }

    suspend fun result(userId: String, chatId: UUID, turnId: UUID): ClientRestResult? = dataSource.read { connection ->
        connection.prepareStatement("""
            $SELECT_RESULT
            join client_requests r on r.chat_id = e.chat_id and r.thread_id = e.id
            where e.user_id = ? and e.chat_id = ? and r.request_id = ? and r.kind = 'rest.turn'
              and r.ack_json->>'error' is null
        """.trimIndent()).use { statement ->
            statement.setString(1, userId)
            statement.setObject(2, chatId)
            statement.setString(3, turnId.toString())
            statement.executeQuery().use { rows ->
                if (!rows.next()) throw ClientContractException("not_found", "Turn not found.")
                val superseded = rows.getObject("turn_id", UUID::class.java) != turnId
                if (superseded) ClientRestResult(error = "turn_superseded") else rows.result()
            }
        }
    }

    suspend fun claim(integrationIds: Set<String>): ClientDeliveryClaim? = dataSource.write { connection ->
        val claim = connection.prepareStatement("""
            $SELECT_RESULT
            where d.next_attempt_at <= now()
              and e.status in ('completed', 'failed', 'cancelled')
              and c.client_integration_id = any (?)
            order by d.next_attempt_at
            limit 1 for update of d skip locked
        """.trimIndent()).use { statement ->
            statement.setArray(1, connection.createArrayOf("text", integrationIds.toTypedArray()))
            statement.executeQuery().use { rows ->
                if (!rows.next()) return@write null
                val turnId = rows.getObject("turn_id", UUID::class.java)
                ClientDeliveryClaim(rows.getObject("thread_id", UUID::class.java),
                    ClientRestEvent(turnId, checkNotNull(rows.result())), rows.getInt("attempts") + 1,
                    checkNotNull(rows.getString("client_integration_id")))
            }
        }
        connection.prepareStatement("""
            update client_rest_deliveries
            set attempts = ?, next_attempt_at = now() + interval '5 seconds' * (1 << least(attempts, 4))
            where thread_id = ?
        """.trimIndent()).use { statement ->
            statement.setInt(1, claim.attempt)
            statement.setObject(2, claim.threadId)
            statement.executeUpdate()
        }
        claim
    }

    suspend fun finishAttempt(claim: ClientDeliveryClaim) = dataSource.write { connection ->
        connection.prepareStatement("""
            update client_rest_deliveries
            set next_attempt_at = null
            where thread_id = ? and turn_id = ? and attempts = ?
        """.trimIndent()).use { statement ->
            statement.setObject(1, claim.threadId)
            statement.setObject(2, claim.event.turnId)
            statement.setInt(3, claim.attempt)
            statement.executeUpdate()
        }
    }

    private fun ResultSet.result(): ClientRestResult? = when (getString("status")) {
        "completed" -> ClientRestResult(
            text = getString("content").orEmpty(),
            attachments = decodeClientReplyAttachments(getString("reply_attachments")).takeIf(List<*>::isNotEmpty),
        )
        "failed" -> ClientRestResult(error = "thread_failed")
        "cancelled" -> ClientRestResult(error = "thread_cancelled")
        else -> null
    }
}

private const val SELECT_RESULT = """
    select d.thread_id, d.turn_id, d.attempts, c.client_integration_id, e.status, m.content,
        m.metadata ->> '$CLIENT_REPLY_ATTACHMENTS_METADATA_KEY' as reply_attachments
    from client_rest_deliveries d
    join agent_executions e on e.id = d.thread_id
    join chats c on c.id = e.chat_id
    left join messages m on m.id = e.assistant_message_id and m.user_id = e.user_id and m.chat_id = e.chat_id
"""
