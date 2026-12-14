package ru.souz.backend.storage.postgres

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ru.souz.backend.crypto.sha256Hex
import ru.souz.backend.settings.service.BackendSettingsProvider
import ru.souz.backend.settings.service.NoLocalModels
import ru.souz.backend.settings.service.MapBackendConfigSource
import ru.souz.db.CodexCredentials

class PostgresBackendServerPreferenceStoreTest {
    @Test
    fun `Codex rotation and rejection replace one JSONB snapshot across restarts`() {
        val config = postgresAppConfig(newPostgresSchema("codex_credentials")).postgres
        val source = MapBackendConfigSource(mapOf("CODEX_ACCESS_TOKEN" to "deploy", "CODEX_REFRESH_TOKEN" to "old",
            "CODEX_ACCOUNT_ID" to "account", "CODEX_EXPIRES_AT" to "1000"), emptyMap())
        PostgresDataSourceFactory.create(config).use { db ->
            val settings = BackendSettingsProvider(PostgresBackendServerPreferenceStore(db), NoLocalModels, source)
            assertEquals("old", settings.codexCredentials?.refreshToken)
            settings.codexCredentials = CodexCredentials("access", "rotated", "account", 2000)
            db.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("select state ->> 'CODEX_REFRESH_TOKEN' from codex_oauth_state").use { rows ->
                        assertTrue(rows.next())
                        assertEquals("rotated", rows.getString(1))
                        assertFalse(rows.next())
                    }
                }
            }
        }
        PostgresDataSourceFactory.create(config).use { db ->
            val settings = BackendSettingsProvider(PostgresBackendServerPreferenceStore(db), NoLocalModels, source)
            assertEquals("rotated", settings.codexCredentials?.refreshToken)
            settings.codexCredentials = null
        }
        PostgresDataSourceFactory.create(config).use { db ->
            val store = PostgresBackendServerPreferenceStore(db)
            assertEquals(mapOf("rejectedDeploymentSha256" to "old".sha256Hex()), store.codexState)
            assertNull(BackendSettingsProvider(store, NoLocalModels, source).codexCredentials)
        }
    }
}
