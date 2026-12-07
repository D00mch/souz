package ru.souz.backend.security

import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.util.AttributeKey
import java.security.MessageDigest
import java.util.UUID
import ru.souz.backend.http.BackendV1Exception

data class RequestIdentity(
    val userId: String,
)

class RequestIdentityPluginConfig {
    var trustedProxyToken: () -> String? = { null }
    var isTrustedClientProxy: (String) -> Boolean = { false }
    var ensureUser: suspend (String) -> Unit = { _ -> }
    var protectedPathPrefix: String = "/v1/"
}

val RequestIdentityPlugin = createApplicationPlugin(
    name = "RequestIdentityPlugin",
    createConfiguration = ::RequestIdentityPluginConfig,
) {
    onCall { call ->
        if (!call.request.path().startsWith(pluginConfig.protectedPathPrefix)) {
            return@onCall
        }
        if (call.isPublicClientContractRequest()) return@onCall
        val identity = resolveRequestIdentity(
            call = call,
            trustedProxyToken = pluginConfig.trustedProxyToken(),
            isTrustedClientProxy = pluginConfig.isTrustedClientProxy,
            ensureUser = pluginConfig.ensureUser,
        )
        call.attributes.put(RequestIdentityAttributeKey, identity)
    }
}

private fun ApplicationCall.isPublicClientContractRequest(): Boolean {
    val path = request.path()
    if (request.httpMethod == HttpMethod.Post && path == "/v1/chats") return true
    if (request.httpMethod == HttpMethod.Get && path == "/v1/ws") return true
    if (request.httpMethod != HttpMethod.Get || !path.startsWith("/v1/chats/")) return false
    val suffix = path.removePrefix("/v1/chats/")
    if (suffix.endsWith("/ws") && '/' !in suffix.removeSuffix("/ws")) return true
    val parts = suffix.split('/')
    return parts.size == 3 && parts[1] == "threads" && parts.all { it.isNotBlank() }
}

fun ApplicationCall.requestIdentity(): RequestIdentity =
    attributes.getOrNull(RequestIdentityAttributeKey)
        ?: throw BackendV1Exception(
            status = HttpStatusCode.InternalServerError,
            code = "internal_error",
            message = "Trusted request identity is unavailable.",
        )

private suspend fun resolveRequestIdentity(
    call: ApplicationCall,
    trustedProxyToken: String?,
    isTrustedClientProxy: (String) -> Boolean,
    ensureUser: suspend (String) -> Unit,
): RequestIdentity {
    val configuredToken = trustedProxyToken?.trim()?.takeIf { it.isNotEmpty() }
    val actualProxyToken = call.request.header(PROXY_AUTH_HEADER)?.trim()
    val trustedClient = actualProxyToken != null && call.isClientRestCommand() && isTrustedClientProxy(actualProxyToken)
    if (!trustedClient && configuredToken == null) {
        throw BackendV1Exception(
            status = HttpStatusCode.InternalServerError,
            code = "backend_misconfigured",
            message = "Trusted proxy token is not configured for /v1 routes.",
        )
    }
    if (!trustedClient && (actualProxyToken == null || configuredToken == null ||
            !MessageDigest.isEqual(actualProxyToken.encodeToByteArray(), configuredToken.encodeToByteArray()))
    ) {
        throw BackendV1Exception(
            status = HttpStatusCode.Unauthorized,
            code = "untrusted_proxy",
            message = "Trusted proxy authentication is required.",
        )
    }
    val userId = call.request.header(USER_ID_HEADER)
        ?: throw BackendV1Exception(
            status = HttpStatusCode.Unauthorized,
            code = "missing_user_identity",
            message = "Trusted user identity is required.",
        )
    val trimmedUserId = userId.trim()
    validateTrustedUserIdShape(trimmedUserId)
    val normalizedUserId = if (trustedClient) {
        canonicalClientUserId(trimmedUserId) ?: invalidTrustedIdentity("Trusted client user identity must be a UUID.")
    } else {
        trimmedUserId
    }
    ensureUser(normalizedUserId)
    return RequestIdentity(userId = normalizedUserId)
}

private fun ApplicationCall.isClientRestCommand(): Boolean {
    val prefix = "/v1/chats/"
    val parts = request.path().takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.split('/') ?: return false
    val method = request.httpMethod
    return when (parts.size) {
        2 -> (method == HttpMethod.Post && (parts[1] == "turns" || parts[1] == "history")) ||
            (method == HttpMethod.Get && parts[1] == "events")
        4 -> parts[1] == "threads" && ((method == HttpMethod.Post && parts[3] == "cancel") ||
            (method == HttpMethod.Get && parts[3] == "result"))
        else -> false
    }
}

private val RequestIdentityAttributeKey = AttributeKey<RequestIdentity>("requestIdentity")

private const val USER_ID_HEADER = "X-User-Id"
private const val PROXY_AUTH_HEADER = "X-Souz-Proxy-Auth"
private const val MAX_TRUSTED_USER_ID_LENGTH: Int = 256

internal fun canonicalClientUserId(value: String): String? =
    runCatching { UUID.fromString(value.trim()).toString() }.getOrNull()

internal fun validateTrustedUserIdShape(userId: String) {
    when {
        userId.isBlank() -> throw invalidTrustedIdentity("Trusted user identity must not be blank.")
        userId.length > MAX_TRUSTED_USER_ID_LENGTH ->
            throw invalidTrustedIdentity("Trusted user identity must be at most 256 characters long.")
        userId.any { it.isISOControl() } ->
            throw invalidTrustedIdentity("Trusted user identity must not contain control characters.")
    }
}

private fun invalidTrustedIdentity(message: String): Nothing =
    throw BackendV1Exception(
        status = HttpStatusCode.Unauthorized,
        code = "invalid_user_identity",
        message = message,
    )
