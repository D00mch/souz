package ru.souz.service.microsoft

import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.future.await
import ru.souz.llms.restJsonMapper
import ru.souz.tool.BadInputException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

internal class MicrosoftGraph(
    private val http: HttpClient,
    private val credentials: suspend (String?) -> Pair<String, String>,
    private val base: URI = URI.create("https://graph.microsoft.com"),
) {
    suspend fun session(): Session {
        val (_, generation) = credentials(null)
        return Session(generation)
    }

    inner class Session(private val generation: String) {
        suspend fun get(path: String, query: Map<String, String> = emptyMap()) =
            request("GET", url(path, query))

        suspend fun post(path: String, payload: Any? = null) =
            request("POST", url(path), payload?.let(restJsonMapper::writeValueAsString), "application/json")

        suspend fun postMime(path: String, base64: String) =
            request("POST", url(path), base64, "text/plain")

        suspend fun delete(path: String, changeKey: String? = null) = request(
            "DELETE", url(path), ifMatch = changeKey?.let { "\"$it\"" },
        )

        suspend fun collect(path: String, query: Map<String, String> = emptyMap(), limit: Int = Int.MAX_VALUE): List<JsonNode> {
            var next: URI? = url(path, query)
            val seen = hashSetOf<URI>()
            val results = ArrayList<JsonNode>()
            while (next != null && results.size < limit) {
                if (!seen.add(next)) throw BadInputException("Microsoft Graph repeated a page.")
                val page = request("GET", next)
                val items = page.path("value")
                if (!items.isArray) throw BadInputException("Microsoft Graph returned an invalid list.")
                results.addAll(items.asSequence().take(limit - results.size).toList())
                next = page.text("@odata.nextLink")?.let(URI::create)
            }
            return results
        }

        private suspend fun request(
            method: String,
            uri: URI,
            content: String? = null,
            type: String? = null,
            ifMatch: String? = null,
        ): JsonNode {
            if (uri.scheme != base.scheme || uri.host != base.host || uri.port != base.port ||
                uri.userInfo != null || uri.fragment != null || uri.normalize() != uri ||
                (uri.path != "/v1.0/me" && !uri.path.startsWith("/v1.0/me/"))
            ) throw BadInputException("Microsoft Graph returned an invalid resource link.")
            val (token, _) = credentials(generation)
            val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(25))
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .header("Prefer", "outlook.body-content-type=\"text\", IdType=\"ImmutableId\"")
            if (content != null && type != null) request.header("Content-Type", type)
            if (ifMatch != null) request.header("If-Match", ifMatch)
            val result = http.sendAsync(
                request.method(method, content?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString(),
            ).await()
            if (result.statusCode() !in 200..299) throw MicrosoftGraphException(result.statusCode())
            if (result.body().isBlank()) return restJsonMapper.nullNode()
            return runCatching { restJsonMapper.readTree(result.body()) }.getOrNull()
                ?: throw BadInputException("Microsoft Graph returned an invalid response.")
        }
    }

    private fun url(path: String, query: Map<String, String> = emptyMap()): URI {
        val params = query.entries.joinToString("&") { (key, value) -> "${segment(key)}=${segment(value)}" }
        return URI.create("$base/v1.0/me$path" + if (params.isEmpty()) "" else "?$params")
    }

    companion object {
        fun itemId(value: String): String {
            if (value.isBlank() || value == "." || value == "..") throw BadInputException("Use an ID returned by Outlook.")
            return segment(value)
        }
        private fun segment(value: String) = URLEncoder.encode(value, UTF_8).replace("+", "%20")
    }
}

internal fun JsonNode.requiredText(key: String) = text(key) ?: throw BadInputException("Microsoft Graph omitted $key.")

internal class MicrosoftGraphException(val status: Int) : Exception(
    when (status) {
        401 -> "Microsoft sign-in is no longer valid. Reconnect in Settings."
        403 -> "Microsoft denied access. Check the account, permissions and organization policy."
        404 -> "The requested Outlook item is unavailable."
        412 -> "The item changed after review. Read it again before requesting approval."
        429 -> "Microsoft is throttling requests. Try again later."
        else -> "Microsoft Graph returned HTTP $status."
    },
)
