package ru.souz.backend.storage.postgres

import java.sql.DriverManager
import kotlin.test.*
import org.flywaydb.core.Flyway
import ru.souz.backend.settings.repository.ACCESS
import ru.souz.backend.settings.repository.ACCOUNT
import ru.souz.backend.settings.repository.EXPIRY
import ru.souz.backend.settings.repository.REFRESH
import ru.souz.backend.settings.repository.REJECTED
import ru.souz.backend.settings.repository.CodexOAuthStore
import ru.souz.backend.settings.repository.fingerprint
import ru.souz.backend.settings.service.BackendSettingsProvider
import ru.souz.backend.settings.service.MapBackendConfigSource
import ru.souz.db.AesGcmSecretCodec

class PostgresCodexOAuthStoreTest {
    @Test
    fun `V32 preserves rotated and tombstoned logins across restarts`() {
        for (rejected in listOf(false, true)) {
            val schema = newPostgresSchema("codex_migration")
            val config = postgresAppConfig(schema).postgres
            val key = "migration-key"
            val deployment = mapOf(ACCESS to "initial", REFRESH to "deploy", ACCOUNT to "account", EXPIRY to "1600000000")
            val legacy = if (rejected) mapOf(REFRESH to "rotated", REJECTED to "deploy")
                else mapOf(REFRESH to "rotated", ACCESS to "active")
            Flyway.configure().dataSource(config.jdbcUrl(), config.user, config.password)
                .schemas(schema).defaultSchema(schema).target("31").load().migrate()
            DriverManager.getConnection(config.jdbcUrl(), config.user, config.password).use { connection ->
                connection.schema = schema
                connection.prepareStatement("insert into backend_server_preferences values (?, ?)").use { statement ->
                    for ((name, value) in legacy) {
                        statement.setString(1, name)
                        statement.setBytes(2, AesGcmSecretCodec.encrypt(key, value).toByteArray())
                        statement.executeUpdate()
                    }
                }
            }
            assertFails { PostgresDataSourceFactory.create(config, masterKey = "wrong-key").close() }
            PostgresDataSourceFactory.create(config, masterKey = key).use { db ->
                val store = PostgresCodexOAuthStore(db)
                db.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("select count(*) from backend_server_preferences").use {
                            assertTrue(it.next()); assertEquals(0, it.getInt(1))
                        }
                    }
                }
                val settings = BackendSettingsProvider(store, MapBackendConfigSource(deployment))
                if (rejected) {
                    assertNull(settings.codexCredentials)
                    assertEquals(mapOf(REJECTED to fingerprint("deploy")), store.read())
                } else {
                    assertEquals("active", settings.codexCredentials?.accessToken)
                    assertEquals("rotated", settings.codexCredentials?.refreshToken)
                    assertEquals("account", settings.codexCredentials?.accountId)
                }
            }
            PostgresDataSourceFactory.create(config).use { db ->
                val store = PostgresCodexOAuthStore(db)
                if (rejected) {
                    assertNull(BackendSettingsProvider(store, MapBackendConfigSource(deployment)).codexCredentials)
                    val replacement = deployment + (REFRESH to "replacement")
                    assertEquals("replacement", BackendSettingsProvider(store, MapBackendConfigSource(replacement)).codexCredentials?.refreshToken)
                    assertTrue(store.read().isEmpty())
                } else assertEquals("rotated", store.read()[REFRESH])
            }
        }
    }
}
