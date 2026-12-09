package ru.souz.backend.attachments

import java.util.UUID
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import ru.souz.runtime.sandbox.RuntimeSandbox
import ru.souz.runtime.sandbox.SandboxCommandRequest

private const val MAX_SECONDS = 600
private const val SAMPLE_RATE = 16_000
private const val WAV_LIMIT = 20_000_000
private val inputFormats = listOf("-protocol_whitelist", "file", "-format_whitelist", "wav,mp3,ogg,flac,mov,matroska,webm,aac")

/** The source is a prepared read-only file in the owner's Docker sandbox. */
internal suspend fun speechWav(sandbox: RuntimeSandbox, source: String): ByteArray {
    val executor = sandbox.commandExecutor
    val probe = executor.execute(SandboxCommandRequest(
        command = listOf("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of",
            "default=noprint_wrappers=1:nokey=1") + inputFormats + source,
        timeoutMillis = 30_000,
    ))
    val seconds = probe.stdout.trim().toDoubleOrNull()
    if (probe.exitCode != 0 || probe.timedOut || seconds == null || !seconds.isFinite() || seconds <= 0) {
        throw AttachmentException("attachment_audio_invalid")
    }
    if (seconds > MAX_SECONDS) throw AttachmentException("attachment_audio_too_long")
    val fs = sandbox.fileSystem
    val target = "${fs.runtimePaths.workspaceRootPath}/.speech-${UUID.randomUUID()}.wav"
    try {
        // Decode one extra second so an understated input duration is rejected instead of silently truncated.
        val result = executor.execute(SandboxCommandRequest(
            command = listOf("ffmpeg", "-nostdin", "-v", "error", "-threads", "1") + inputFormats +
                listOf("-i", source, "-map", "0:a:0", "-map_metadata", "-1", "-t", (MAX_SECONDS + 1).toString(),
                    "-ac", "1", "-ar", SAMPLE_RATE.toString(), "-c:a", "pcm_s16le", "-fs", WAV_LIMIT.toString(), target),
            timeoutMillis = 60_000,
        ))
        if (result.exitCode != 0 || result.timedOut) throw AttachmentException("attachment_audio_conversion_failed")
        return runInterruptible(Dispatchers.IO) {
            val bytes = fs.openInputStream(fs.resolveExistingFile(target)).use { it.readAttachmentBytes(WAV_LIMIT) }
            AudioSystem.getAudioInputStream(bytes.inputStream()).use {
                val format = it.format
                if (format.encoding != AudioFormat.Encoding.PCM_SIGNED || format.isBigEndian ||
                    format.sampleRate != SAMPLE_RATE.toFloat() || format.channels != 1 ||
                    format.sampleSizeInBits != 16 || it.frameLength <= 0) throw AttachmentException("attachment_audio_invalid")
                if (it.frameLength > MAX_SECONDS * SAMPLE_RATE) throw AttachmentException("attachment_audio_too_long")
            }
            bytes
        }
    } finally {
        fs.resolvePath(target).takeIf { it.exists }?.let(fs::delete)
    }
}

private fun ByteArray.matches(offset: Int, marker: String): Boolean =
    offset >= 0 && offset <= size - marker.length && marker.indices.all { this[offset + it].toInt() == marker[it].code }

private fun ByteArray.unsigned(index: Int): Int = this[index].toInt() and 255

/** An Opus identification packet is the only packet on the first Ogg page. */
internal fun hasOpusHeader(bytes: ByteArray): Boolean {
    if (bytes.size < 47 || !bytes.matches(0, "OggS") || bytes[4] != 0.toByte() || bytes[5] != 2.toByte()) return false
    val segments = bytes.unsigned(26)
    val packet = 27 + segments
    return segments > 0 && bytes.matches(packet, "OpusHead") && packet + 19 <= bytes.size &&
        bytes.unsigned(packet - 1) in 1..254 && bytes.unsigned(27) >= 19 &&
        bytes.unsigned(packet + 8) in 1..15 && bytes[packet + 9] != 0.toByte()
}

/** Walk page boundaries so a header alone or a truncated provider response never becomes a voice reply. */
internal fun isCompleteOpusStream(bytes: ByteArray): Boolean {
    if (!hasOpusHeader(bytes)) return false
    var page = 0
    var index = 0
    var hasAudio = false
    while (page <= bytes.size - 27) {
        if (!bytes.matches(page, "OggS") || bytes[page + 4] != 0.toByte()) return false
        val segments = bytes.unsigned(page + 26)
        val payload = page + 27 + segments
        if (payload > bytes.size) return false
        val end = payload + (page + 27 until payload).sumOf(bytes::unsigned)
        if (end > bytes.size) return false
        if (index == 1 && !bytes.matches(payload, "OpusTags")) return false
        if (index >= 2 && end > payload) hasAudio = true
        if (bytes.unsigned(page + 5) and 4 != 0) return end == bytes.size && hasAudio
        page = end
        index++
    }
    return false
}
