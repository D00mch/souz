package ru.souz.backend.client

import com.fasterxml.jackson.databind.DeserializationFeature
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import ru.souz.llms.LLMRequest
import ru.souz.llms.restJsonMapper

private val atlasEnvironments = setOf("ift", "mvp", "preprod", "prod")
private val atlasLoopbackHosts = setOf("localhost", "127.0.0.1", "[::1]")

class AtlasToolCatalogConfig(val url: String, val environment: String, internal val token: String) {
    internal fun validate() {
        val uri = httpUri(url)
        require(uri != null && (uri.scheme == "https" || uri.host in atlasLoopbackHosts)) {
            "The Atlas Hub URL must use HTTPS outside loopback."
        }
        require(environment in atlasEnvironments) { "Invalid Atlas Hub environment." }
        require(token.isNotBlank() && token == token.trim() && token.none(Char::isISOControl)) {
            "Atlas Hub requires a valid service token."
        }
    }
}

internal class AtlasToolCatalog(
    private val config: AtlasToolCatalogConfig,
    private val http: HttpClient,
) {
    private data class Project(val id: String, val excluded: Set<String>)
    private class Entry {
        val lock = Mutex()
        var refreshAt: Instant = Instant.EPOCH
        var tools: List<ClientToolDefinition>? = null
    }

    private val entries = ConcurrentHashMap<Project, Entry>()
    private val logger = LoggerFactory.getLogger(AtlasToolCatalog::class.java)
    private val schemaReader = restJsonMapper.readerFor(LLMRequest.Parameters::class.java)
        .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    suspend fun tools(projectId: String, excluded: Set<String>): List<ClientToolDefinition>? {
        val project = Project(projectId, excluded)
        val entry = entries.computeIfAbsent(project) { Entry() }
        return entry.lock.withLock {
            if (Instant.now().isBefore(entry.refreshAt)) return@withLock entry.tools
            entry.tools = try {
                withTimeoutOrNull(2.seconds) { load(project) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn("Atlas catalog is unavailable for project {} ({})", projectId, error.javaClass.simpleName)
                null
            }
            entry.refreshAt = Instant.now().plusSeconds(if (entry.tools == null) 2 else 30)
            entry.tools
        }
    }

    private suspend fun load(project: Project): List<ClientToolDefinition> {
        val endpoint = "${config.url.trimEnd('/')}/v1/environments/${config.environment}/apps/${project.id}"
        val request = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofSeconds(2))
            .header("Authorization", "Bearer ${config.token}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .GET()
            .build()
        val reply = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).await()
        check(reply.statusCode() == 200) { "Atlas project request failed." }
        val app = restJsonMapper.readTree(reply.body())
        if (app.path("archived").asBoolean() || app.path("stopped").asBoolean()) return emptyList()

        val record = app.path("record")
        val registry = record.path("registry")
        val functions = record.path("content").path(project.id).path("functions")
        check(app.path("generation").asLong() >= 1 && registry.path("id").asText() == project.id &&
            registry.path("format").asText() == "app-catalog.project" && registry.path("revision").asText().isNotBlank() &&
            functions.isArray) { "Invalid Atlas project snapshot." }
        val tools = functions.mapNotNull { function ->
            check(function.path("registry").path("format").asText() == "gigachat.signature") { "Invalid Atlas function format." }
            val signature = function.path("content")
            val name = signature.path("name").asText()
            if (name in project.excluded) return@mapNotNull null
            ClientToolDefinition(name, signature.path("description").asText(),
                schemaReader.readValue(signature.path("parameters").traverse()))
        }
        return tools.normalizeClientTools(clientToolDiscoveryNames)
    }
}
