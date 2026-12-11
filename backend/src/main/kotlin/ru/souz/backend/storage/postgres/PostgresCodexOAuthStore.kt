package ru.souz.backend.storage.postgres

import com.fasterxml.jackson.module.kotlin.readValue
import javax.sql.DataSource
import ru.souz.backend.settings.repository.CodexOAuthStore
import ru.souz.backend.settings.repository.REJECTED
import ru.souz.llms.restJsonMapper

class PostgresCodexOAuthStore(private val dataSource: DataSource) : CodexOAuthStore {
    override fun read(): Map<String, String> = dataSource.connection.use { connection ->
        connection.prepareStatement("select state from codex_oauth_state where singleton").use { statement ->
            statement.executeQuery().use { rows ->
                if (rows.next()) restJsonMapper.readValue<Map<String, String>>(rows.getString(1)) else emptyMap()
            }
        }
    }

    override fun replace(state: Map<String, String>) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """insert into codex_oauth_state (state) values (?::jsonb)
                   on conflict (singleton) do update set state = excluded.state""",
            ).use { statement ->
                statement.setString(1, restJsonMapper.writeValueAsString(state))
                statement.executeUpdate()
            }
        }
    }

    override fun clearRejection(fingerprint: String): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement("delete from codex_oauth_state where state ->> '$REJECTED' = ?").use { statement ->
            statement.setString(1, fingerprint)
            statement.executeUpdate() == 1
        }
    }
}
