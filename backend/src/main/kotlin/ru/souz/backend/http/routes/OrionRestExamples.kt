package ru.souz.backend.http.routes

import com.fasterxml.jackson.databind.JsonNode
import io.ktor.openapi.GenericElement
import io.ktor.openapi.JsonSchema
import io.ktor.openapi.JsonType
import io.ktor.openapi.Parameters
import ru.souz.backend.http.BackendOpenApiSecurity
import ru.souz.llms.restJsonMapper

internal object OrionRestExamples {
    private const val USER = "550e8400-e29b-41d4-a716-446655440000"

    val create = example("""
        {"userId":"$USER","requestId":"orion-example-create","clientType":"backend",
         "parameters":{"orionDeviceId":"example-device"}}
    """)
    val turn = example("""
        {"requestId":"orion-example-turn","payload":{
          "device":{"userId":"$USER","deviceId":"example-device","deviceType":"tv_box","capabilities":["speech","screen","device_tools"]},
          "content":{"type":"text","source":"text","text":"And after that?"},
          "history":[
            {"role":"user","content":{"type":"text","source":"text","text":"Which day follows Monday?"}},
            {"role":"assistant","content":{"type":"text","source":"text","text":"Tuesday."}}
          ]
        }}
    """)
    val history = example("""
        {"requestId":"orion-example-history","payload":{
          "role":"user","content":{"type":"text","source":"text","text":"My week starts on Monday."}
        }}
    """)
    val cancel = example("""{"requestId":"orion-example-cancel"}""")

    private fun example(raw: String): GenericElement = restJsonMapper.readTree(raw).asExample()

    private fun JsonNode.asExample(): GenericElement = when {
        isObject -> GenericElement(properties().associate { it.key to it.value.asExample() })
        isArray -> GenericElement(map { it.asExample() })
        else -> GenericElement(asText())
    }
}

internal fun Parameters.Builder.orionIdentityHeaders() {
    header(BackendOpenApiSecurity.PROXY_AUTH_HEADER) {
        description = "Required on Orion-bound chats."
        required = false
        schema = JsonSchema(type = JsonType.STRING)
    }
    header(BackendOpenApiSecurity.USER_IDENTITY_HEADER) {
        description = "Required on Orion-bound chats and must match the chat owner's UUID."
        required = false
        schema = JsonSchema(type = JsonType.STRING, format = "uuid")
    }
}
