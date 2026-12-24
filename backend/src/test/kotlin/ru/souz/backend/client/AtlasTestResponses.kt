package ru.souz.backend.client

import com.fasterxml.jackson.databind.JsonNode
import com.sun.net.httpserver.HttpExchange
import java.util.UUID

internal fun HttpExchange.replyAtlas(json: String, size: Int? = null, chunked: Boolean = false) {
    val data = json.encodeToByteArray()
    sendResponseHeaders(200, if (chunked) 0 else (size ?: data.size).toLong())
    responseBody.use { out ->
        out.write(data)
        if (size != null) out.write(ByteArray(size - data.size) { ' '.code.toByte() })
    }
}

internal fun atlasSnapshot(origin: String): String {
    val version = UUID.randomUUID()
    return """
        {"generation":1,"record":{"registry":{"id":"speaker","format":"app-catalog.project","revision":"1"},
         "content":{"applications":[{"appVersions":[{"app_version_id":"$version","backend":{"executor_type":"orion_http",
          "config":{"app_info":{},"adapters":{"clock":{"http":{"endpoint":"$origin/time","timeout":"2s"}}}}}}]}],
         "speaker":{"functions":[{"registry":{"format":"gigachat.signature","speaker":{"route":{"skill":"clock"}}},
          "app_version_id":"$version","content":{"name":"get_time","description":"Clock","parameters":{"type":"object"}}}]}}}}
    """.trimIndent()
}

internal fun atlasSkillResult(request: JsonNode) =
    """{"messageName":"DATA_FOR_GIGACHAT","messageId":${request["messageId"]},
        "sessionId":${request["sessionId"]},"uuid":${request["uuid"]},
        "payload":{"function_result":{"name":"get_time","content":"15:30"}}}"""
