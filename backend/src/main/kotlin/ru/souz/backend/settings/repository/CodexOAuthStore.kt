package ru.souz.backend.settings.repository

import java.security.MessageDigest
import java.util.HexFormat

interface CodexOAuthStore {
    fun read(): Map<String, String>
    fun replace(state: Map<String, String>)
    fun clearRejection(fingerprint: String): Boolean
}

internal const val ACCESS = "CODEX_ACCESS_TOKEN"
internal const val REFRESH = "CODEX_REFRESH_TOKEN"
internal const val ACCOUNT = "CODEX_ACCOUNT_ID"
internal const val EXPIRY = "CODEX_EXPIRES_AT"
internal const val REJECTED = "CODEX_REJECTED_DEPLOY_REFRESH_TOKEN"

internal fun fingerprint(token: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))
