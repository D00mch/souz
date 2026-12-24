package ru.souz.http

import java.io.IOException
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

internal const val MAX_RESPONSE_BYTES = 1_048_576L
internal const val MAX_JSON_DEPTH = 64

/** Bounds JSON and SSE before the client can accumulate a frame. */
internal class RestrictedResponseBody(private val delegate: ResponseBody) : ResponseBody() {
    private val guarded = object : ForwardingSource(delegate.source()) {
        private var total = 0L
        private val json = JsonDepthGuard()
        private val sse = this@RestrictedResponseBody.delegate.contentType()?.let {
            it.type == "text" && it.subtype == "event-stream"
        } == true
        private var prefix = 0
        private var dataLine = false
        private var lineEmpty = true
        private var previousCr = false
        private var startBytes = 0

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (byteCount == 0L) return 0
            try {
                val chunk = Buffer()
                val read = super.read(chunk, minOf(byteCount, 8_192, MAX_RESPONSE_BYTES - total + 1))
                if (read <= 0) return read
                total += read
                if (total > MAX_RESPONSE_BYTES) throw IOException("Response exceeds the byte limit.")
                val bytes = chunk.readByteArray()
                bytes.forEach { byte -> if (sse) acceptSse(byte.toInt() and 255) else json.accept(byte.toInt() and 255) }
                sink.write(bytes)
                return read
            } catch (failure: IOException) {
                super.close()
                throw failure
            }
        }

        private fun acceptSse(c: Int) {
            if (startBytes < 3 && c == listOf(0xef, 0xbb, 0xbf)[startBytes]) {
                startBytes++
                return
            }
            startBytes = 3
            if (c == 10 && previousCr) {
                previousCr = false
                return
            }
            previousCr = c == 13
            if (c == 10 || c == 13) {
                if (lineEmpty) json.reset()
                prefix = 0
                dataLine = false
                lineEmpty = true
            } else {
                lineEmpty = false
                if (dataLine) json.accept(c)
                else if (prefix >= 0) {
                    if (c == "data:"[prefix].code) {
                        prefix++
                        if (prefix == 5) dataLine = true
                    } else prefix = -1
                }
            }
        }
    }.buffer()

    override fun contentType() = delegate.contentType()
    override fun contentLength() = delegate.contentLength()
    override fun source(): BufferedSource = guarded
}

/** UTF-8 continuation bytes cannot alias JSON punctuation; no unbounded strings or nesting stack. */
private class JsonDepthGuard {
    private var depth = 0
    private var quoted = false
    private var escaped = false

    fun reset() {
        depth = 0
        quoted = false
        escaped = false
    }

    fun accept(c: Int) {
        if (quoted) {
            when {
                escaped -> escaped = false
                c == 92 -> escaped = true
                c == 34 -> quoted = false
            }
        } else when (c) {
            34 -> quoted = true
            123, 91 -> {
                depth++
                if (depth > MAX_JSON_DEPTH) throw IOException("JSON exceeds the nesting limit.")
            }
            125, 93 -> depth--
        }
    }
}
