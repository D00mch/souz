package ru.souz.backend.storage.postgres

import com.fasterxml.jackson.module.kotlin.readValue
import javax.sql.DataSource
import ru.souz.backend.settings.repository.BackendServerPreferenceStore
import ru.souz.db.AesGcmSecretCodec

class PostgresBackendServerPreferenceStore(
    private val dataSource: DataSource,
    private val masterKey: String,
) : BackendServerPreferenceStore {
    override var codexState: Map<String, String>
        get() = dataSource.connection.use { connection ->
            connection.prepareStatement("select state from codex_oauth_state where singleton").use { statement ->
                statement.executeQuery().use { rows ->
                    if (rows.next()) {
                        val encrypted = postgresStorageMapper.readValue<String>(rows.getString(1))
                        postgresStorageMapper.readValue<Map<String, String>>(AesGcmSecretCodec.decrypt(masterKey, encrypted))
                    } else emptyMap()
                }
            }
        }
        set(value) {
            val encrypted = AesGcmSecretCodec.encrypt(masterKey, postgresStorageMapper.writeValueAsString(value))
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """insert into codex_oauth_state (state) values (?::jsonb)
                       on conflict (singleton) do update set state = excluded.state"""
                ).use { statement ->
                    statement.setString(1, postgresStorageMapper.writeValueAsString(encrypted))
                    statement.executeUpdate()
                }
            }
        }
}
