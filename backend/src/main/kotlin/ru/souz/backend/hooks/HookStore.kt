package ru.souz.backend.hooks

import com.fasterxml.jackson.module.kotlin.readValue
import io.ktor.http.HttpStatusCode
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.storage.postgres.postgresStorageMapper
import ru.souz.backend.storage.postgres.read
import ru.souz.backend.storage.postgres.validateAttachments
import ru.souz.backend.storage.postgres.write
import ru.souz.llms.FileContent

internal data class HookReceipt(
    val id: UUID,
    val hookId: String,
    val userId: String,
    val chatId: UUID,
    val payload: String,
    val revision: String,
    val status: String,
    val errorCode: String?,
    val llmCalls: Int,
    val totalTokens: Long,
    val attachments: List<FileContent>,
)

internal class HookStore(private val dataSource: DataSource, private val config: HookConfig) {
    suspend fun checkAdmission(hook: HookDefinition, hash: String, key: String?): HookAccepted? = dataSource.read { c ->
        c.checkAdmission(hook, hash, key)
    }

    private fun Connection.checkAdmission(hook: HookDefinition, hash: String, key: String?): HookAccepted? {
        if (key != null) prepare("select id, user_id, payload_hash from hook_receipts where hook_id = ? and event_key = ?", hook.hookId, key).use { s ->
            s.executeQuery().use { rows ->
                if (rows.next()) {
                    if (rows.getString("user_id") != hook.ownerUserId || rows.getString("payload_hash") != hash) throw hookError(409, "idempotency_conflict")
                    return HookAccepted(rows.getObject("id", UUID::class.java), duplicate = true)
                }
            }
        }
        prepare("""
            select
              (select count(*) from hook_receipts where hook_id = ? and status in ('pending', 'running')) as pending,
              (select count(*) from hook_receipts where user_id = ?
                and created_at >= date_trunc('day', now() at time zone 'UTC') at time zone 'UTC') as today
        """, hook.hookId, hook.ownerUserId).use { s ->
            s.executeQuery().use {
                it.next()
                if (it.getInt("pending") >= config.queuePerHook || it.getInt("today") >= config.eventsPerUserPerDay) {
                    throw hookError(429, "hook_admission_limit")
                }
            }
        }
        return null
    }

    suspend fun accept(
        snapshot: LoadedHook, payload: String, key: String?,
        attachments: List<FileContent> = emptyList(), hash: String = sha256(payload.toByteArray()),
    ): HookAccepted = dataSource.write { c ->
        val hook = snapshot.definition
        // Serialize admission for this owner without blocking foreign-key checks on users.
        c.prepare("select id from users where id = ? for no key update", hook.ownerUserId).use { s ->
            s.executeQuery().use { if (!it.next()) throw hookError(503, "hook_owner_unavailable") }
        }
        c.checkAdmission(hook, hash, key)?.let { return@write it }
        c.validateAttachments(hook.ownerUserId, attachments)
        val chatId = UUID.randomUUID()
        c.prepare("""
            insert into chats(id, user_id, client_type, request_id, payload_hash, title)
            values (?, ?, 'hook', ?, ?, ?)
        """, chatId, hook.ownerUserId, "internal:$chatId", "internal:$chatId", "Hook: ${hook.hookId}").use { s ->
            s.executeUpdate()
        }
        c.prepare("""
            insert into hook_receipts(id, hook_id, user_id, chat_id, event_key, payload_hash, payload, revision, attachments)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb) returning id
        """, UUID.randomUUID(), hook.hookId, hook.ownerUserId, chatId, key, hash, payload, snapshot.revision,
            postgresStorageMapper.writeValueAsString(attachments)).use { s ->
            s.executeQuery().use { it.next(); HookAccepted(it.getObject("id", UUID::class.java), duplicate = false) }
        }
    }

    suspend fun find(userId: String, id: UUID): HookReceipt? = dataSource.read { c ->
        c.prepare("select * from hook_receipts where user_id = ? and id = ?", userId, id).use { s ->
            s.executeQuery().use { if (it.next()) it.receipt() else null }
        }
    }

    suspend fun active(): List<HookReceipt> = dataSource.read { c ->
        c.prepare("""
            select distinct on (hook_id) * from hook_receipts
            where status in ('pending', 'running') order by hook_id, ordinal
        """).use { s ->
            s.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.receipt()) } }
        }
    }

    suspend fun update(id: UUID, status: String, errorCode: String? = null) = dataSource.write { c ->
        c.prepare("update hook_receipts set status = ?, error_code = ? where id = ?", status, errorCode, id).use { s ->
            s.executeUpdate()
        }
    }

    suspend fun recordTokens(id: UUID, tokens: Int) {
        if (tokens <= 0) return
        dataSource.write { c ->
            c.prepare("update hook_receipts set total_tokens = total_tokens + ? where id = ?", tokens, id).use { s ->
                s.executeUpdate()
            }
        }
    }

    suspend fun reserveLlmCall(receipt: HookReceipt) = dataSource.write { c ->
        c.prepare("""
            insert into hook_daily_usage(user_id, day, llm_calls) values (?, (now() at time zone 'UTC')::date, 1)
            on conflict (user_id, day) do update set llm_calls = hook_daily_usage.llm_calls + 1
            where hook_daily_usage.llm_calls < ? returning llm_calls
        """, receipt.userId, config.llmCallsPerUserPerDay).use { s ->
            s.executeQuery().use { if (!it.next()) throw hookError(429, "hook_daily_llm_limit") }
        }
        c.prepare("""
            update hook_receipts set llm_calls = llm_calls + 1
            where id = ? and status = 'running' and llm_calls < ? returning llm_calls
        """, receipt.id, config.llmCallsPerEvent).use { s ->
            s.executeQuery().use { if (!it.next()) throw hookError(429, "hook_execution_llm_limit") }
        }
    }

    companion object {
        /** JobService owns retries; this receipt records synchronous admission to agent execution. */
        fun recordScheduledDispatch(connection: Connection, executionId: UUID, occurrenceKey: String) {
            connection.prepare("""
                insert into scheduled_hook_receipts(execution_id, occurrence_key) values (?, ?)
            """, executionId, occurrenceKey).use { it.executeUpdate() }
        }
    }
}

private fun Connection.prepare(sql: String, vararg values: Any?) = prepareStatement(sql.trimIndent()).apply {
    values.forEachIndexed { index, value -> setObject(index + 1, value) }
}

private fun ResultSet.receipt() = HookReceipt(
    id = getObject("id", UUID::class.java), hookId = getString("hook_id"), userId = getString("user_id"),
    chatId = getObject("chat_id", UUID::class.java), payload = getString("payload"),
    revision = getString("revision"), status = getString("status"),
    errorCode = getString("error_code"),
    llmCalls = getInt("llm_calls"), totalTokens = getLong("total_tokens"),
    attachments = postgresStorageMapper.readValue(getString("attachments")),
)

internal fun hookError(status: Int, code: String) = BackendV1Exception(HttpStatusCode.fromValue(status), code, code.replace('_', ' ') + ".")
