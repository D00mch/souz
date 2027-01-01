package ru.souz.mcp

import io.ktor.client.HttpClient
import ru.souz.http.NetworkPolicy
import ru.souz.http.restrictedHttpClient

fun mcpNetworkPolicy(): NetworkPolicy = NetworkPolicy(
    privateEndpoints = System.getenv("MCP_PRIVATE_ENDPOINT_ALLOWLIST").orEmpty().split(',')
        .map(String::trim).filter(String::isNotEmpty).toSet(),
    allowPublicHttp = true,
)

fun createMcpHttpClient(policy: NetworkPolicy = mcpNetworkPolicy()): HttpClient =
    restrictedHttpClient(policy) { install(McpOAuthPlugin) }
