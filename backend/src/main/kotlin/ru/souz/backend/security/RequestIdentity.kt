package ru.souz.backend.security

import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.util.AttributeKey
import ru.souz.backend.http.BackendV1Exception

data class RequestIdentity(
    val userId: String,
)

class RequestIdentityPluginConfig {
    var trustedProxyToken: () -> String? = { null }
    var ensureUser: suspend (String) -> Unit = { _ -> }
    var protectedPathPrefix: String = "/v1/"
    internal var handlesOwnIdentity: (ApplicationCall) -> Boolean = { false }
}

val RequestIdentityPlugin = createApplicationPlugin(
    name = "RequestIdentityPlugin",
    createConfiguration = ::RequestIdentityPluginConfig,
) {
    onCall { call ->
        if (!call.request.path().startsWith(pluginConfig.protectedPathPrefix)) {
            return@onCall
        }
        if (pluginConfig.handlesOwnIdentity(call) || call.isPublicClientContractRequest()) return@onCall
        val identity = resolveRequestIdentity(
            call = call,
            trustedProxyToken = pluginConfig.trustedProxyToken(),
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

internal suspend fun resolveRequestIdentity(
    call: ApplicationCall,
    trustedProxyToken: String?,
    ensureUser: suspend (String) -> Unit,
): RequestIdentity {
    val configuredToken = trustedProxyToken?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw BackendV1Exception(
            status = HttpStatusCode.InternalServerError,
            code = "backend_misconfigured",
            message = "Trusted proxy token is not configured for /v1 routes.",
        )
    val actualProxyToken = call.trustedProxyCredential()
    if (actualProxyToken != configuredToken) {
        throw BackendV1Exception(
            status = HttpStatusCode.Unauthorized,
            code = "untrusted_proxy",
            message = "Trusted proxy authentication is required.",
        )
    }
    val userId = call.trustedUserId()
    ensureUser(userId)
    return RequestIdentity(userId)
}

internal fun ApplicationCall.trustedUserId(): String {
    val userId = request.header(USER_ID_HEADER)
        ?: throw BackendV1Exception(
            status = HttpStatusCode.Unauthorized,
            code = "missing_user_identity",
            message = "Trusted user identity is required.",
        )
    val normalizedUserId = userId.trim()
    validateTrustedUserIdShape(normalizedUserId)
    return normalizedUserId
}

private val RequestIdentityAttributeKey = AttributeKey<RequestIdentity>("requestIdentity")

private const val USER_ID_HEADER = "X-User-Id"
private const val PROXY_AUTH_HEADER = "X-Souz-Proxy-Auth"
internal fun ApplicationCall.trustedProxyCredential(): String? = request.header(PROXY_AUTH_HEADER)?.trim()
private const val MAX_TRUSTED_USER_ID_LENGTH: Int = 256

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
