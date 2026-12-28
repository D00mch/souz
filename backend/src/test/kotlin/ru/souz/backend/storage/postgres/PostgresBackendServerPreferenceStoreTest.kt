package ru.souz.backend.storage.postgres

import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ru.souz.backend.crypto.sha256Hex
import ru.souz.backend.settings.service.BackendSettingsProvider
import ru.souz.backend.settings.service.NoLocalModels
import ru.souz.backend.settings.service.MapBackendConfigSource
import ru.souz.db.CodexCredentials

class PostgresBackendServerPreferenceStoreTest {
    @Test
    fun `Codex rotation and rejection replace one encrypted snapshot across restarts`() {
        val config = postgresAppConfig(newPostgresSchema("codex_credentials")).postgres
        val source = MapBackendConfigSource(mapOf("CODEX_ACCESS_TOKEN" to "deploy", "CODEX_REFRESH_TOKEN" to "old",
            "CODEX_ACCOUNT_ID" to "account", "CODEX_EXPIRES_AT" to "1000"), emptyMap())
        val key = "test-master-key"
        val rotated = CodexCredentials("test-access-token-rotated", "test-refresh-token-rotated", "account", 2000)
        PostgresDataSourceFactory.create(config).use { db ->
            val settings = BackendSettingsProvider(PostgresBackendServerPreferenceStore(db, key), NoLocalModels, source)
            assertEquals("old", settings.codexCredentials?.refreshToken)
            settings.codexCredentials = rotated
            db.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("select state #>> '{}', state ->> 'CODEX_REFRESH_TOKEN' from codex_oauth_state").use { rows ->
                        assertTrue(rows.next())
                        val raw = rows.getString(1)
                        assertTrue(raw.startsWith("enc:v1:"))
                        assertFalse(raw.contains(rotated.accessToken))
                        assertFalse(raw.contains(rotated.refreshToken))
                        assertNull(rows.getString(2))
                        assertFalse(rows.next())
                    }
                }
            }
            assertFailsWith<AEADBadTagException> { PostgresBackendServerPreferenceStore(db, "wrong-key").codexState }
        }
        PostgresDataSourceFactory.create(config).use { db ->
            val settings = BackendSettingsProvider(PostgresBackendServerPreferenceStore(db, key), NoLocalModels, source)
            val restored = assertNotNull(settings.codexCredentials)
            assertEquals(rotated.accessToken, restored.accessToken)
            assertEquals(rotated.refreshToken, restored.refreshToken)
            assertEquals(rotated.accountId, restored.accountId)
            assertEquals(rotated.expiresAt, restored.expiresAt)
            settings.codexCredentials = null
        }
        PostgresDataSourceFactory.create(config).use { db ->
            val store = PostgresBackendServerPreferenceStore(db, key)
            assertEquals(mapOf("rejectedDeploymentSha256" to "old".sha256Hex()), store.codexState)
            assertNull(BackendSettingsProvider(store, NoLocalModels, source).codexCredentials)
        }
    }
}
