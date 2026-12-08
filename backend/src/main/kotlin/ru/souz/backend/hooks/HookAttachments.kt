package ru.souz.backend.hooks

import io.ktor.http.ContentDisposition
import io.ktor.http.HttpHeaders
import io.ktor.http.cio.MultipartEvent
import io.ktor.http.cio.parseMultipart
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.io.readByteArray
import ru.souz.backend.attachments.attachmentName
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.storage.postgres.postgresStorageMapper

internal const val MAX_HOOK_MULTIPART_BYTES = 10_000_000
internal const val MAX_HOOK_FILES = 5

internal data class HookUpload(val name: String, val bytes: ByteArray)

internal data class HookMultipart(val payload: String, val files: List<HookUpload>) {
    // The prefix keeps multipart fingerprints distinct from every legacy JSON digest.
    val hash: String get() {
        val manifest = listOf(payload, files.map { listOf(it.name, sha256(it.bytes)) })
        return "multipart:" + sha256(postgresStorageMapper.writeValueAsBytes(manifest))
    }
}

@OptIn(InternalAPI::class)
internal suspend fun parseHookMultipart(body: ByteArray, contentType: String): HookMultipart = try {
    coroutineScope {
        var payload: String? = null
        val files = mutableListOf<HookUpload>()
        val parts = parseMultipart(ByteReadChannel(body), contentType, body.size.toLong(), MAX_HOOK_MULTIPART_BYTES.toLong())
        for (part in parts) {
            try {
                if (part !is MultipartEvent.MultipartPart) continue
                val header = part.headers.await().getAll(HttpHeaders.ContentDisposition).singleOrNull()
                    ?: throw hookError(400, "invalid_hook_multipart")
                val disposition = ContentDisposition.parse(header.toString())
                if (!disposition.disposition.equals("form-data", ignoreCase = true)) throw hookError(400, "invalid_hook_multipart")
                val name = disposition.parameter(ContentDisposition.Parameters.Name)
                val filename = disposition.parameter(ContentDisposition.Parameters.FileName)
                when {
                    name == "payload" && filename == null && payload == null -> {
                        val bytes = part.body.readRemaining(HookDefinitions.MAX_BODY_BYTES + 1L).use { it.readByteArray() }
                        if (bytes.size > HookDefinitions.MAX_BODY_BYTES) throw hookError(413, "hook_payload_too_large")
                        payload = decodeUtf8(bytes).also(::parseHookJson)
                    }
                    name == "files" && filename != null -> {
                        if (files.size >= MAX_HOOK_FILES) throw hookError(400, "invalid_hook_files")
                        val bytes = part.body.readRemaining().use { it.readByteArray() }
                        if (bytes.isEmpty()) throw hookError(400, "empty_hook_file")
                        files += HookUpload(attachmentName(filename), bytes)
                    }
                    else -> throw hookError(400, "invalid_hook_multipart")
                }
            } finally {
                part.releaseSuspend()
            }
        }
        if (files.isEmpty()) throw hookError(400, "hook_files_required")
        HookMultipart(payload ?: throw hookError(400, "hook_payload_required"), files)
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (known: BackendV1Exception) {
    throw known
} catch (_: Exception) {
    throw hookError(400, "invalid_hook_multipart")
}
