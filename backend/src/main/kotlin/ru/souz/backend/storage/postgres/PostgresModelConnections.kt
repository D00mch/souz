package ru.souz.backend.storage.postgres

import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource
import ru.souz.backend.keys.service.ModelConnection

class PostgresModelConnections(private val db: DataSource) {
    suspend fun list(owner: String): List<ModelConnection> = db.read { connection ->
        connection.prepareStatement(
            "select id, alias, base_url, model_id, disable_thinking from user_model_connections where user_id = ? order by alias"
        ).use { statement ->
            statement.setString(1, owner)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.modelConnection()) } }
        }
    }

    suspend fun contains(owner: String, alias: String): Boolean = db.read { connection ->
        connection.prepareStatement("select exists(select 1 from user_model_connections where user_id = ? and alias = ?)").use { statement ->
            statement.setString(1, owner)
            statement.setString(2, alias)
            statement.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }
    }

    suspend fun encryptedConnection(owner: String, alias: String): String? = db.read { connection ->
        connection.prepareStatement("select encrypted_connection from user_model_connections where user_id = ? and alias = ?").use { statement ->
            statement.setString(1, owner)
            statement.setString(2, alias)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    suspend fun get(owner: String, id: UUID): Pair<ModelConnection, String>? = db.read { connection ->
        connection.prepareStatement("select * from user_model_connections where user_id = ? and id = ?").use { statement ->
            statement.setString(1, owner)
            statement.setObject(2, id)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.modelConnection() to rows.getString("encrypted_connection") else null
            }
        }
    }

    suspend fun save(owner: String, model: ModelConnection, encryptedConnection: String, create: Boolean): Boolean = db.write { connection ->
        val sql = if (create) {
            """insert into user_model_connections (alias, base_url, model_id, disable_thinking, encrypted_connection, user_id, id)
               values (?, ?, ?, ?, ?, ?, ?) on conflict do nothing"""
        } else {
            """update user_model_connections set alias = ?, base_url = ?, model_id = ?, disable_thinking = ?, encrypted_connection = ?
               where user_id = ? and id = ?"""
        }
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, model.alias)
            statement.setString(2, model.baseUrl)
            statement.setString(3, model.modelId)
            statement.setBoolean(4, model.disableThinking)
            statement.setString(5, encryptedConnection)
            statement.setString(6, owner)
            statement.setObject(7, model.id)
            statement.executeUpdate() == 1
        }
    }

    suspend fun delete(owner: String, id: UUID): Boolean = db.write { connection ->
        connection.prepareStatement("delete from user_model_connections where user_id = ? and id = ?").use { statement ->
            statement.setString(1, owner)
            statement.setObject(2, id)
            statement.executeUpdate() == 1
        }
    }

    private fun ResultSet.modelConnection() = ModelConnection(
        getObject("id", UUID::class.java), getString("alias"), getString("base_url"),
        getString("model_id"), getBoolean("disable_thinking"),
    )
}
