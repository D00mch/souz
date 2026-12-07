package ru.souz.backend.mcp

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.nio.file.Path
import ru.souz.backend.common.BackendConfigurationException
import ru.souz.backend.config.BackendConfigSource
import ru.souz.backend.settings.model.UserMcpServer
import ru.souz.mcp.McpConnection
import ru.souz.mcp.McpConnectionRejected
import ru.souz.mcp.McpNetworkPolicy
import ru.souz.mcp.McpServerConfig

class McpConnectionProfiles private constructor(
    private val profiles: Map<String, Profile>,
    private val env: (String) -> String?,
) {
    private val protectedEndpoints = profiles.values.mapTo(hashSetOf()) { it.url }

    internal fun connection(owner: String, serverId: String, server: UserMcpServer): McpConnection {
        val endpoint = McpNetworkPolicy.normalizedEndpoint(requireNotNull(server.url))
        val profileId = server.authProfile
        if (profileId == null) {
            val httpsVariant = if (endpoint.startsWith("http://")) {
                McpNetworkPolicy.normalizedEndpoint("https://${endpoint.removePrefix("http://")}")
            } else endpoint
            if (httpsVariant in protectedEndpoints) {
                throw McpConnectionRejected("This MCP endpoint requires HTTPS and an authorization profile.")
            }
            return McpConnection()
        }
        if (!McpServerConfig.ID_PATTERN.matches(profileId)) {
            throw McpConnectionRejected("MCP authorization profile IDs must contain 1 to 64 letters, digits, underscores or hyphens.")
        }
        val profile = profiles[profileId]
        if (profile == null || profile.owner != owner || profile.serverId != serverId || profile.url != endpoint) {
            throw McpConnectionRejected("The MCP authorization profile does not match this owner, server ID, and endpoint.")
        }
        val token = env(profile.tokenEnv)?.takeIf(BEARER_TOKEN::matches)
            ?: throw McpConnectionRejected("The MCP authorization profile has no usable Bearer token.")
        return McpConnection(
            bearerToken = token,
            toolPolicy = profile.shbe?.let { ShbeMcpToolPolicy(it.accountId, it.tools) },
        )
    }

    private data class Profile(
        val serverId: String,
        val url: String,
        val owner: String,
        val type: String,
        val tokenEnv: String,
        val shbe: Shbe? = null,
    )

    private data class Shbe(val accountId: String, val tools: Set<String>)

    companion object {
        val EMPTY = McpConnectionProfiles(emptyMap()) { null }

        internal fun load(source: BackendConfigSource): McpConnectionProfiles {
            val path = source.env("SOUZ_MCP_PROFILES_FILE")?.trim()?.takeIf(String::isNotEmpty) ?: return EMPTY
            val decoded = try {
                jacksonObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue<Map<String, Profile?>>(Path.of(path).toFile())
            } catch (_: Exception) {
                throw BackendConfigurationException("SOUZ_MCP_PROFILES_FILE must contain a valid MCP profile map.")
            }
            val profiles = decoded.mapValues { (id, entry) ->
                val profile = entry ?: throw BackendConfigurationException("MCP profile entries must be objects.")
                checkConfig(McpServerConfig.ID_PATTERN.matches(id) && McpServerConfig.ID_PATTERN.matches(profile.serverId),
                    "Profile and server IDs must contain 1 to 64 letters, digits, underscores or hyphens.")
                checkConfig(profile.owner.isNotBlank(), "Every profile requires a Souz owner.")
                checkConfig(profile.type == "bearer", "The only supported profile type is bearer.")
                checkConfig(ENV_NAME.matches(profile.tokenEnv), "tokenEnv must be an environment variable name.")
                val endpoint = try {
                    McpNetworkPolicy.normalizedEndpoint(profile.url)
                } catch (_: IllegalArgumentException) {
                    throw BackendConfigurationException("MCP profile URLs must be valid HTTPS URLs without user information or fragments.")
                }
                checkConfig(endpoint.startsWith("https://"), "MCP profile URLs must use HTTPS.")
                profile.shbe?.let {
                    checkConfig(it.accountId.isNotBlank() && it.tools.isNotEmpty() && it.tools.none(String::isBlank),
                        "An SHBE policy requires an account ID and a nonempty tool allowlist.")
                }
                profile.copy(url = endpoint)
            }
            return McpConnectionProfiles(profiles, source::env)
        }

        private fun checkConfig(condition: Boolean, message: String) {
            if (!condition) throw BackendConfigurationException(message)
        }

        private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
        // Bearer credential syntax in RFC 6750, section 2.1.
        private val BEARER_TOKEN = Regex("[A-Za-z0-9._~+/-]+=*")
    }
}
