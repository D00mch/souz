package ru.souz.backend.storage.postgres

import org.flywaydb.core.api.migration.BaseJavaMigration
import org.flywaydb.core.api.migration.Context
import ru.souz.backend.settings.repository.ACCESS
import ru.souz.backend.settings.repository.ACCOUNT
import ru.souz.backend.settings.repository.EXPIRY
import ru.souz.backend.settings.repository.REFRESH
import ru.souz.backend.settings.repository.REJECTED
import ru.souz.backend.settings.repository.fingerprint
import ru.souz.db.AesGcmSecretCodec
import ru.souz.llms.restJsonMapper

/** Flyway commits the schema, conversion and removal of the old rows in one transaction. */
internal class V32__Codex_oauth_state(private val masterKey: String?) : BaseJavaMigration() {
    override fun migrate(context: Context) {
        val connection = context.connection
        connection.createStatement().use { statement ->
            statement.execute("""create table codex_oauth_state (
                singleton boolean primary key default true check (singleton),
                state jsonb not null
            )""")
            val state = statement.executeQuery(
                """delete from backend_server_preferences
                   where preference_key in ('$ACCESS', '$REFRESH', '$ACCOUNT', '$EXPIRY', '$REJECTED')
                   returning preference_key, encrypted_value""",
            ).use { rows ->
                buildMap {
                    while (rows.next()) {
                        val key = rows.getString(1)
                        val value = AesGcmSecretCodec.decrypt(requireNotNull(masterKey) { "Codex migration requires SOUZ_MASTER_KEY" },
                            rows.getBytes(2).toString(Charsets.UTF_8))
                        put(key, if (key == REJECTED) fingerprint(value) else value)
                    }
                }
            }
            if (state.isEmpty()) return
            // A marker can precede an interrupted sequence of legacy tombstone writes.
            val migrated = state[REJECTED]?.let { mapOf(REJECTED to it) } ?: state
            connection.prepareStatement("insert into codex_oauth_state (state) values (?::jsonb)").use { insert ->
                insert.setString(1, restJsonMapper.writeValueAsString(migrated))
                insert.executeUpdate()
            }
        }
    }
}
