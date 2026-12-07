package ru.souz.backend.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.module.kotlin.readValue
import java.net.URI
import ru.souz.backend.common.BackendConfigurationException
import ru.souz.llms.restJsonMapper

data class ClientRestIntegration(
    val proxyToken: String,
    val webhookUrl: String? = null,
    val outboundToken: String? = null,
    val mcpUrl: String? = null,
) {
    override fun toString(): String = "ClientRestIntegration(mcpEnabled=${mcpUrl != null})"
}

internal fun loadRestClients(json: String?): Map<String, ClientRestIntegration> = try {
    if (json == null) emptyMap() else restJsonMapper.readValue(json)
} catch (_: JsonProcessingException) {
    throw BackendConfigurationException("SOUZ_REST_CLIENTS must be a JSON object keyed by integration ID.")
}

internal fun Map<String, ClientRestIntegration>.validateRestClients() {
    val tokens = mutableSetOf<String>()
    for ((id, client) in this) {
        require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"))) { "Invalid REST client integration ID." }
        require(client.proxyToken.isNotBlank() && client.proxyToken == client.proxyToken.trim() && tokens.add(client.proxyToken)) {
            "Each REST client integration requires a distinct proxy token."
        }
        val endpoints = listOfNotNull(client.webhookUrl, client.mcpUrl)
        val token = client.outboundToken
        require(if (token == null) endpoints.isEmpty() else token.isNotBlank() && token.none(Char::isISOControl)) {
            "A webhook or MCP endpoint requires a valid outbound token."
        }
        for (endpoint in endpoints) {
            val uri = runCatching { URI.create(endpoint) }.getOrNull()
            require(uri != null && (uri.scheme == "http" || uri.scheme == "https") && uri.host != null && uri.userInfo == null &&
                uri.query == null && uri.fragment == null && !uri.path.isNullOrEmpty()) { "Invalid REST client endpoint." }
        }
    }
}
