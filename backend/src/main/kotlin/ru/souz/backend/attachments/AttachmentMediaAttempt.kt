package ru.souz.backend.attachments

import java.util.UUID
import javax.sql.DataSource
import ru.souz.backend.storage.postgres.write
import ru.souz.llms.ToolInvocationMeta

/** The V25 receipt table also accepts namespaced voice fingerprints. Existing image fingerprints stay valid. */
internal suspend fun DataSource.claimMediaAttempt(meta: ToolInvocationMeta, fingerprint: String): Boolean {
    val execution = meta.requestId ?: throw AttachmentException("attachment_execution_required")
    return write(networkTimeoutMillis = 15_000) { connection ->
        connection.prepareStatement(
            """
                insert into image_generation_attempts(user_id, execution_id, fingerprint) values (?, ?, ?)
                on conflict do nothing
            """.trimIndent(),
        ).use {
            it.queryTimeout = 10
            it.setString(1, meta.userId)
            it.setObject(2, UUID.fromString(execution))
            it.setString(3, fingerprint)
            it.executeUpdate() == 1
        }
    }
}
