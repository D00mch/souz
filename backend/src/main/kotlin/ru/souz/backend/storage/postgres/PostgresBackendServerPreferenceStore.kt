package ru.souz.backend.storage.postgres

import com.fasterxml.jackson.module.kotlin.readValue
import javax.sql.DataSource
import ru.souz.backend.settings.repository.BackendServerPreferenceStore

class PostgresBackendServerPreferenceStore(private val dataSource: DataSource) : BackendServerPreferenceStore {
    override var codexState: Map<String, String>
        get() = dataSource.connection.use { connection ->
            connection.prepareStatement("select state from codex_oauth_state where singleton").use { statement ->
                statement.executeQuery().use { rows ->
                    if (rows.next()) postgresStorageMapper.readValue<Map<String, String>>(rows.getString(1)) else emptyMap()
                }
            }
        }
        set(value) {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """insert into codex_oauth_state (state) values (?::jsonb)
                       on conflict (singleton) do update set state = excluded.state"""
                ).use { statement ->
                    statement.setString(1, postgresStorageMapper.writeValueAsString(value))
                    statement.executeUpdate()
                }
            }
        }
}
