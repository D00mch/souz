package ru.souz.backend.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.module.kotlin.readValue
import java.net.URI
import ru.souz.backend.config.BackendConfigSource
import ru.souz.backend.common.BackendConfigurationException
import ru.souz.llms.restJsonMapper

internal const val LEGACY_CLIENT_INTEGRATION = "legacy"

data class ClientRestIntegration(
    val proxyToken: String? = null,
    val outboundToken: String? = null,
    val webhookUrl: String? = null,
    val mcpUrl: String? = null,
    val deliveryMcpUrl: String? = null,
) {
    override fun toString(): String = "ClientRestIntegration()"
}

data class OrionRestConfig(
    val serviceUrl: String? = null,
    val serviceToken: String? = null,
    val advertiseUrl: String? = null,
    val deliveryMcpUrl: String? = null,
    val toolMcpUrl: String? = null,
    val integrations: Map<String, ClientRestIntegration> = emptyMap(),
) {
    internal val clients: Map<String, ClientRestIntegration> = integrations.mapValues { (_, integration) ->
        integration.copy(deliveryMcpUrl = integration.deliveryMcpUrl ?: integration.mcpUrl)
    } + (LEGACY_CLIENT_INTEGRATION to ClientRestIntegration(
        outboundToken = serviceToken,
        webhookUrl = serviceUrl?.let { "$it/v1/souz/events" },
        mcpUrl = toolMcpUrl ?: serviceUrl?.let { "$it/v1/souz/mcp" },
        deliveryMcpUrl = deliveryMcpUrl ?: serviceUrl?.let { "$it/v1/souz/mcp" },
    ))

    fun validate() {
        for (address in listOfNotNull(serviceUrl, advertiseUrl)) {
            val uri = httpAddress(address)
            if (uri == null || uri.path.orEmpty().trimEnd('/').isNotEmpty()) {
                throw BackendConfigurationException("Orion REST service and advertised URLs must be HTTP(S) origins.")
            }
        }
        if (listOfNotNull(deliveryMcpUrl, toolMcpUrl).any { httpAddress(it) == null }) {
            throw BackendConfigurationException("Orion MCP providers require an HTTP(S) URL.")
        }
        if (listOfNotNull(serviceUrl, toolMcpUrl, deliveryMcpUrl).isNotEmpty() &&
            (serviceToken.isNullOrBlank() || serviceToken.any(Char::isISOControl))
        ) {
            throw BackendConfigurationException("Orion REST callbacks require a valid SOUZ_ORION_SERVICE_TOKEN.")
        }
        val tokens = mutableSetOf<String>()
        for ((id, client) in integrations) {
            val token = client.proxyToken
            val urls = listOfNotNull(client.webhookUrl, client.mcpUrl, client.deliveryMcpUrl)
            if (id == LEGACY_CLIENT_INTEGRATION || !id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) ||
                token.isNullOrBlank() || token != token.trim() || token.any(Char::isISOControl) || !tokens.add(token) ||
                urls.any { httpAddress(it) == null } ||
                (urls.isNotEmpty() && (client.outboundToken.isNullOrBlank() || client.outboundToken.any(Char::isISOControl)))
            ) throw BackendConfigurationException("Invalid REST client integration configuration.")
        }
    }

    companion object {
        internal fun load(source: BackendConfigSource): OrionRestConfig = OrionRestConfig(
            serviceUrl = source.env("SOUZ_ORION_SERVICE_URL")?.trimEnd('/')?.takeIf(String::isNotBlank),
            serviceToken = source.env("SOUZ_ORION_SERVICE_TOKEN")?.takeIf(String::isNotBlank),
            advertiseUrl = source.env("SOUZ_REST_ADVERTISE_URL")?.trimEnd('/')?.takeIf(String::isNotBlank),
            deliveryMcpUrl = source.env("SOUZ_ORION_DELIVERY_MCP_URL")?.takeIf(String::isNotBlank),
            toolMcpUrl = source.env("SOUZ_ORION_TOOL_MCP_URL")?.takeIf(String::isNotBlank),
            integrations = source.env("SOUZ_REST_CLIENTS")?.let(::parseIntegrations).orEmpty(),
        )

        private fun parseIntegrations(json: String): Map<String, ClientRestIntegration> = try {
            restJsonMapper.readValue(json)
        } catch (_: JsonProcessingException) {
            throw BackendConfigurationException("SOUZ_REST_CLIENTS must be a JSON object keyed by integration ID.")
        }
    }
}

internal fun httpAddress(value: String): URI? = runCatching { URI(value) }.getOrNull()?.takeIf {
    (it.scheme == "http" || it.scheme == "https") && it.host != null && it.userInfo == null &&
        it.rawQuery == null && it.rawFragment == null && it.port in -1..65535
}
