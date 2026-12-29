package ru.souz.llms.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.okhttp.OkHttp
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.Protocol
import ru.souz.http.NetworkPolicy
import ru.souz.http.httpClientDefaults
import ru.souz.http.restrictedHttpClient
import ru.souz.llms.openai.openAiTlsDefaults
import ru.souz.mcp.createMcpHttpClient

/** Process-owned HTTP clients shared by provider adapters. */
class ProviderHttpClients(
    val standard: HttpClient,
    val openAi: HttpClient,
    val jev: HttpClient = standard,
    val mcp: HttpClient,
    val externalModels: HttpClient = createExternalModelClient(emptyList()),
) : AutoCloseable {
    constructor() : this(createProviderHttpClients())

    private constructor(clients: List<HttpClient>) : this(clients[0], clients[1], clients[2], clients[3], clients[4])

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return

        var failure: Throwable? = null
        for (client in listOf(standard, openAi, jev, mcp, externalModels).distinct()) {
            try {
                client.close()
            } catch (closeFailure: Throwable) {
                if (failure == null) {
                    failure = closeFailure
                } else {
                    failure.addSuppressed(closeFailure)
                }
            }
        }
        failure?.let { throw it }
    }
}

private fun createProviderHttpClients(): List<HttpClient> {
    val clients = mutableListOf<HttpClient>()
    try {
        clients += createStandardProviderHttpClient()
        clients += createOpenAiProviderHttpClient()
        clients += createOkHttpProviderHttpClient()
        clients += createMcpHttpClient()
        clients += createExternalModelClient(System.getenv("SOUZ_MODEL_ENDPOINT_ALLOWLIST").orEmpty().split(','))
        return clients
    } catch (failure: Throwable) {
        clients.forEach { client ->
            runCatching { client.close() }.exceptionOrNull()?.let(failure::addSuppressed)
        }
        throw failure
    }
}

fun createExternalModelClient(allowedBaseUrls: List<String>): HttpClient {
    val endpoints = allowedBaseUrls.map { it.trim().trimEnd('/') }.filter(String::isNotEmpty)
        .mapTo(mutableSetOf()) { "$it/chat/completions" }
    return restrictedHttpClient(NetworkPolicy(endpoints, allowPublicHttp = false))
}

fun createStandardProviderHttpClient(): HttpClient =
    HttpClient(CIO) {
        providerHttpClientDefaults()
    }

/** Fixed OkHttp HTTP/1.1 transport; the host owns its pool and lifecycle. */
fun createOkHttpProviderHttpClient(): HttpClient = HttpClient(OkHttp) {
    providerHttpClientDefaults()
    engine {
        val pool = ConnectionPool(5, 60, TimeUnit.SECONDS)
        config {
            connectionPool(pool)
            protocols(listOf(Protocol.HTTP_1_1))
            retryOnConnectionFailure(false)
        }
    }
}

fun createOpenAiProviderHttpClient(): HttpClient =
    HttpClient(CIO) {
        providerHttpClientDefaults()
        openAiTlsDefaults()
    }

/** Shared plugin contract for production clients and MockEngine-based tests. */
fun <T : HttpClientEngineConfig> HttpClientConfig<T>.providerHttpClientDefaults() = httpClientDefaults()
