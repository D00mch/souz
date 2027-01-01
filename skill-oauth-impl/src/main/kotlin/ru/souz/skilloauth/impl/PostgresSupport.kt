package ru.souz.skilloauth.impl

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun <T> DataSource.withConnection(block: suspend (Connection) -> T): T =
    withContext(Dispatchers.IO) {
        connection.use { block(it) }
    }

internal suspend fun <T> DataSource.withTransaction(block: suspend (Connection) -> T): T =
    withConnection { connection ->
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        var committed = false
        try {
            val result = block(connection)
            connection.commit()
            committed = true
            result
        } finally {
            if (!committed) connection.rollback()
            connection.autoCommit = previousAutoCommit
        }
    }

internal fun PreparedStatement.setInstant(index: Int, value: Instant?) {
    if (value == null) {
        setNull(index, Types.TIMESTAMP_WITH_TIMEZONE)
    } else {
        setObject(index, OffsetDateTime.ofInstant(value, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
    }
}

internal fun ResultSet.instant(column: String): Instant =
    getObject(column, OffsetDateTime::class.java).toInstant()

internal fun ResultSet.instantOrNull(column: String): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()

internal fun PreparedStatement.setScopes(index: Int, scopes: List<String>) {
    setArray(index, connection.createArrayOf("text", scopes.toTypedArray()))
}

internal fun ResultSet.scopes(column: String): List<String> =
    @Suppress("UNCHECKED_CAST")
    (getArray(column).array as Array<String>).toList()
