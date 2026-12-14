package ru.souz.backend.storage.postgres

import kotlin.test.Test
import kotlin.test.assertEquals
import ru.souz.backend.settings.service.BackendSettingsProvider
import ru.souz.backend.settings.service.NoLocalModels
import ru.souz.backend.settings.service.MapBackendConfigSource
import ru.souz.db.AesGcmSecretCodec
import ru.souz.db.CodexCredentials
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PostgresBackendServerPreferenceStoreTest {
    @Test
    fun `rotation replaces legacy values with one encrypted login and rejection survives restart`() {
        val config = postgresAppConfig(newPostgresSchema("codex_credentials")).postgres
        val source = MapBackendConfigSource(mapOf("CODEX_ACCESS_TOKEN" to "deploy", "CODEX_REFRESH_TOKEN" to "old",
            "CODEX_ACCOUNT_ID" to "account", "CODEX_EXPIRES_AT" to "1000"), emptyMap())
        val key = "test-master-key"
        PostgresDataSourceFactory.create(config).use { db ->
            db.connection.use { connection ->
                connection.prepareStatement("insert into backend_server_preferences(preference_key, encrypted_value) values ('CODEX_REFRESH_TOKEN', ?)").use {
                    it.setBytes(1, AesGcmSecretCodec.encrypt(key, "legacy").toByteArray())
                    it.executeUpdate()
                }
                val settings = BackendSettingsProvider(PostgresBackendServerPreferenceStore(db, key), NoLocalModels, source)
                assertEquals("legacy", settings.codexCredentials?.refreshToken)
                settings.codexCredentials = CodexCredentials("access", "rotated", "account", 2000)
                connection.createStatement().use { statement ->
                    statement.executeQuery("select encrypted_value from backend_server_preferences").use {
                        assertTrue(it.next() && it.getBytes(1).decodeToString().startsWith("enc:v1:") && !it.next())
                    }
                }
            }
        }
        PostgresDataSourceFactory.create(config).use { db ->
            fun restart() = BackendSettingsProvider(PostgresBackendServerPreferenceStore(db, key), NoLocalModels, source)
            assertEquals("rotated", restart().codexCredentials?.refreshToken)
            restart().codexCredentials = null
            assertNull(restart().codexCredentials)
        }
    }
}
