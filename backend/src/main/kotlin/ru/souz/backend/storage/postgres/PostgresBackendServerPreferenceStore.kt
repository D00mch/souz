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
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "select preference_key, encrypted_value from backend_server_preferences where preference_key in ($LEGACY, 'CODEX_OAUTH')"
                ).use { rows ->
                    val legacy = mutableMapOf<String, String>()
                    while (rows.next()) {
                        val key = rows.getString(1)
                        val value = AesGcmSecretCodec.decrypt(masterKey, rows.getBytes(2).decodeToString())
                        if (key == "CODEX_OAUTH") return postgresStorageMapper.readValue(value)
                        legacy[key] = value
                    }
                    legacy
                }
            }
        }
        set(value) {
            val encrypted = AesGcmSecretCodec.encrypt(masterKey, postgresStorageMapper.writeValueAsString(value))
            // Retire the individual fields atomically with the first rotation or terminal rejection.
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """with retired as (delete from backend_server_preferences where preference_key in ($LEGACY))
                       insert into backend_server_preferences(preference_key, encrypted_value) values ('CODEX_OAUTH', ?)
                       on conflict (preference_key) do update set encrypted_value = excluded.encrypted_value, updated_at = now()"""
                ).use {
                    it.setBytes(1, encrypted.toByteArray())
                    it.executeUpdate()
                }
            }
        }

    private companion object {
        const val LEGACY = "'CODEX_ACCESS_TOKEN','CODEX_REFRESH_TOKEN','CODEX_ACCOUNT_ID','CODEX_EXPIRES_AT','CODEX_REJECTED_DEPLOY_REFRESH_TOKEN'"
    }
}
