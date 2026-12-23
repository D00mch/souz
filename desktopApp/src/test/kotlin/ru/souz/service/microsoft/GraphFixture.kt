package ru.souz.service.microsoft

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CopyOnWriteArrayList

internal class GraphFixture(
    private val respond: (Request) -> Pair<Int, String>,
) : AutoCloseable {
    data class Request(val method: String, val path: String, val query: String?, val body: String, val ifMatch: String?)

    val requests = CopyOnWriteArrayList<Request>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base: URI = URI.create("http://127.0.0.1:${server.address.port}")
    var generation = "account-a"
    val graph = MicrosoftGraph(HttpClient.newHttpClient(), { expected ->
        check(expected == null || expected == generation) { "The account changed." }
        "fixture-access" to generation
    }, base)

    init {
        server.createContext("/") { exchange ->
            exchange.use {
                val request = Request(
                    exchange.requestMethod,
                    exchange.requestURI.path,
                    exchange.requestURI.query,
                    exchange.requestBody.readAllBytes().toString(UTF_8),
                    exchange.requestHeaders.getFirst("If-Match"),
                )
                requests += request
                val (status, payload) = respond(request)
                val bytes = payload.toByteArray(UTF_8)
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
            }
        }
        server.start()
    }

    override fun close() = server.stop(0)
}
