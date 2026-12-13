package ru.souz.backend.http.routes

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentDisposition.Parameters.FileName
import io.ktor.http.ContentDisposition.Parameters.Name
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.JsonSchema
import io.ktor.openapi.JsonType
import io.ktor.openapi.ReferenceOr
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.contentType
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import okhttp3.MultipartReader
import okio.buffer
import okio.source
import ru.souz.backend.attachments.attachmentName
import ru.souz.backend.hooks.HookAccepted
import ru.souz.backend.hooks.HookDefinitions
import ru.souz.backend.hooks.HookRequest
import ru.souz.backend.hooks.HookService
import ru.souz.backend.hooks.HookStatus
import ru.souz.backend.hooks.hookError
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.http.describePublic
import ru.souz.backend.http.describeV1
import ru.souz.backend.http.jsonBody
import ru.souz.backend.http.jsonResponse
import ru.souz.backend.http.requireUserIdFromTrustedProxy
import ru.souz.backend.http.uuidPathParameter
import ru.souz.backend.http.v1ErrorResponses

private const val MAX_HOOK_MULTIPART_BYTES = 10_000_000
private const val MAX_HOOK_FILES = 5
private val excludedVerifierHeaders = setOf("host", "x-user-id", "x-souz-proxy-auth")

internal fun Route.hookRoutes(service: HookService) {
    post("/hooks/{hookId}") {
        val authorization = call.request.headers.getAll("Authorization")?.singleOrNull()
        val accepted = service.withRequest(call.parameters["hookId"].orEmpty(), authorization) { definition ->
            val request = call.receiveHookRequest(isBearer = definition.definition.auth != null)
            service.accept(definition, request, request.headers["idempotency-key"]?.singleOrNull())
        }
        call.respond(if (accepted.duplicate) HttpStatusCode.OK else HttpStatusCode.Accepted, accepted)
    }.describePublic("invokeHook", "Hooks", "Invoke a workspace hook", "Authenticates with the configured Bearer secret or verifier in the owner's sandbox before admission. Verifiers receive raw body bytes and supply the event ID. 202 means persisted, not completed.") {
        security { requirement("hookBearer"); requirement(emptyMap()) }
        parameters {
            path("hookId") { schema = JsonSchema(type = JsonType.STRING) }
            header("Idempotency-Key") { required = false; schema = JsonSchema(type = JsonType.STRING, maxLength = 200) }
        }
        requestBody {
            jsonBody<Map<String, Any?>>("JSON event up to 64 KiB, or Bearer-only multipart with one payload JSON field and 1–5 files; total body up to 10000000 bytes. Files require configured attachment storage.")
            ContentType.MultiPart.FormData {
                schema = JsonSchema(type = JsonType.OBJECT, required = listOf("payload", "files"), properties = mapOf(
                    "payload" to ReferenceOr.Value(JsonSchema(type = JsonType.STRING, description = "JSON event, at most 65536 UTF-8 bytes.")),
                    "files" to ReferenceOr.Value(JsonSchema(type = JsonType.ARRAY, minItems = 1, maxItems = MAX_HOOK_FILES,
                        items = ReferenceOr.Value(JsonSchema(type = JsonType.STRING, format = "binary")))),
                ))
            }
        }
        responses {
            jsonResponse<HookAccepted>(HttpStatusCode.Accepted, "Durable receipt.")
            jsonResponse<HookAccepted>(HttpStatusCode.OK, "Previously accepted receipt.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound, HttpStatusCode.Conflict, HttpStatusCode.RequestTimeout, HttpStatusCode.PayloadTooLarge, HttpStatusCode.UnsupportedMediaType, HttpStatusCode.TooManyRequests, HttpStatusCode.ServiceUnavailable)
        }
    }
    post("/v1/hooks/reload") {
        call.respond(mapOf("hookIds" to service.reload(call.requireUserIdFromTrustedProxy())))
    }.describeV1("reloadHooks", "Hooks", "Reload owned workspace hooks", "Replaces this allowed owner's snapshot; invalid files disable the owner's hooks. No files are created.") {
        responses {
            jsonResponse<Map<String, List<String>>>(HttpStatusCode.OK, "Enabled, unambiguous hook IDs.")
            v1ErrorResponses(HttpStatusCode.Forbidden)
        }
    }
    get("/v1/hooks/receipts/{receiptId}") {
        val id = runCatching { UUID.fromString(call.parameters["receiptId"]) }.getOrNull()
            ?: throw hookError(400, "invalid_hook_receipt_id")
        call.respond(service.status(call.requireUserIdFromTrustedProxy(), id))
    }.describeV1("getHookReceipt", "Hooks", "Get an owned hook result", "Returns status, execution (including chatId for events, options and cancellation), usage and final response. Delivery is recorded in the execution's tool events.") {
        parameters { uuidPathParameter("receiptId", "Receipt UUID returned by invokeHook.") }
        responses {
            jsonResponse<HookStatus>(HttpStatusCode.OK, "Owned receipt and execution result.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }
}

private suspend fun ApplicationCall.receiveHookRequest(isBearer: Boolean): HookRequest {
    val contentType = request.contentType()
    val multipart = contentType.match(ContentType.MultiPart.FormData)
    if (multipart && !isBearer) throw hookError(415, "hook_multipart_requires_bearer")
    if (isBearer && !multipart && !contentType.match(ContentType.Application.Json)) throw hookError(400, "hook_json_required")
    val headers = request.headers.entries().associate { it.key.lowercase() to it.value }
    if (headers.size > 32 || headers.entries.sumOf { (name, values) -> name.length + values.sumOf(String::length) } > 16_384) {
        throw hookError(400, "hook_headers_too_large")
    }
    val limit = if (multipart) MAX_HOOK_MULTIPART_BYTES else HookDefinitions.MAX_BODY_BYTES
    val body = withTimeoutOrNull(if (multipart) 15.seconds else 5.seconds) {
        receiveChannel().readRemaining(limit + 1L).use { it.readByteArray() }
    } ?: throw hookError(408, "hook_body_timeout")
    if (body.size > limit) throw hookError(413, "hook_payload_too_large")
    val keys = headers["idempotency-key"]
    if (isBearer && keys != null && keys.size != 1) throw hookError(400, "invalid_idempotency_key")
    val hookRequest = HookRequest(
        request.local.method.value, request.path(),
        headers - excludedVerifierHeaders, body,
    )
    return if (multipart) hookRequest.unpackMultipart(contentType) else hookRequest
}

private fun HookRequest.unpackMultipart(type: ContentType): HookRequest = try {
    val boundary = requireNotNull(type.parameter("boundary"))
    require(boundary.isNotBlank() && boundary.length <= 70)
    MultipartReader(body.inputStream().source().buffer(), boundary).use { reader -> readParts(reader) }
} catch (error: BackendV1Exception) {
    throw error
} catch (_: Exception) {
    throw hookError(400, "invalid_hook_multipart")
}

private fun HookRequest.readParts(reader: MultipartReader): HookRequest {
    var payload: ByteArray? = null
    val files = mutableListOf<Pair<String, ByteArray>>()
    for (part in generateSequence(reader::nextPart)) {
        val disposition = ContentDisposition.parse(part.headers.values(HttpHeaders.ContentDisposition).single())
        require(disposition.disposition.equals("form-data", ignoreCase = true))
        val filename = disposition.parameter(FileName)
        when (disposition.parameter(Name)) {
            "payload" -> {
                require(filename == null && payload == null)
                payload = part.readPayload()
            }
            "files" -> files += part.readFile(requireNotNull(filename), files.size)
            else -> throw hookError(400, "invalid_hook_multipart")
        }
    }
    if (files.isEmpty()) throw hookError(400, "hook_files_required")
    return copy(body = payload ?: throw hookError(400, "hook_payload_required"), files = files)
}

private fun MultipartReader.Part.readPayload(): ByteArray {
    if (body.request(HookDefinitions.MAX_BODY_BYTES + 1L)) throw hookError(413, "hook_payload_too_large")
    return body.readByteArray()
}

private fun MultipartReader.Part.readFile(filename: String, previousFiles: Int): Pair<String, ByteArray> {
    if (previousFiles >= MAX_HOOK_FILES) throw hookError(400, "invalid_hook_files")
    if (body.exhausted()) throw hookError(400, "empty_hook_file")
    return attachmentName(filename) to body.readByteArray()
}
