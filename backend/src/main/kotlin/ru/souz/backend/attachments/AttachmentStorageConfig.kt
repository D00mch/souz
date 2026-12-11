package ru.souz.backend.attachments

import java.net.URI
import java.net.URISyntaxException
import ru.souz.backend.config.BackendConfigSource

class AttachmentStorageConfig(
    val endpoint: String,
    val bucket: String,
    val accessKey: String,
    val secretKey: String,
    val region: String = "us-east-1",
    val pathStyleAccess: Boolean = true,
    val maxFileBytes: Int = 20_000_000,
    val maxConcurrentUploads: Int = 16,
    val maxOwnerBytes: Long = 1_000_000_000,
    val maxOwnerFiles: Int = 1_000,
    val maxTotalBytes: Long = 100_000_000_000,
    val maxTotalFiles: Int = 100_000,
    val saveBudget: AttachmentSaveBudget = AttachmentSaveBudget(),
    val voice: AttachmentVoiceConfig = AttachmentVoiceConfig(),
) {
    init {
        val uri = try { URI(endpoint) } catch (_: URISyntaxException) {
            throw IllegalArgumentException("Invalid attachment S3 endpoint.")
        }
        require(uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && uri.path.orEmpty() in setOf("", "/")) {
            "Attachment S3 endpoint must be an HTTP(S) origin without credentials."
        }
        require(region.isNotBlank() && accessKey.isNotBlank() && secretKey.isNotBlank()) {
            "Attachment S3 region and credentials are required."
        }
        require(bucket.matches(Regex("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) && !bucket.contains("..")) {
            "Invalid attachment bucket name."
        }
        require(maxFileBytes in 1..100_000_000) { "Attachment file limit must be between 1 and 100000000 bytes." }
        require(maxConcurrentUploads in 1..1_000) { "Attachment transfer concurrency must be between 1 and 1000." }
        require(maxOwnerBytes > 0 && maxTotalBytes > 0 && maxOwnerFiles > 0 && maxTotalFiles > 0) {
            "Attachment storage quotas must be positive."
        }
    }

    override fun toString(): String = "AttachmentStorageConfig(configured=true)"

    companion object {
        fun load(source: BackendConfigSource): AttachmentStorageConfig? {
            fun value(key: String) = source.value("SOUZ_ATTACHMENTS_$key", "souz.attachments.${key.lowercase()}")
                ?.trim()?.takeIf(String::isNotEmpty)
            fun required(key: String) = requireNotNull(value(key)) { "Attachment $key is required." }
            fun <T : Any> parsed(key: String, default: T, parse: (String) -> T?): T =
                value(key)?.let { requireNotNull(parse(it)) { "Invalid attachment $key." } } ?: default
            val endpoint = value("S3_ENDPOINT") ?: return null
            val defaults = AttachmentSaveBudget()
            return AttachmentStorageConfig(
                endpoint = endpoint,
                bucket = required("S3_BUCKET"),
                accessKey = required("S3_ACCESS_KEY"),
                secretKey = required("S3_SECRET_KEY"),
                region = value("S3_REGION") ?: "us-east-1",
                pathStyleAccess = parsed("S3_PATH_STYLE", true, String::toBooleanStrictOrNull),
                maxFileBytes = parsed("MAX_FILE_BYTES", 20_000_000, String::toIntOrNull),
                maxConcurrentUploads = parsed("MAX_CONCURRENT_UPLOADS", 16, String::toIntOrNull),
                maxOwnerBytes = parsed("MAX_OWNER_BYTES", 1_000_000_000L, String::toLongOrNull),
                maxOwnerFiles = parsed("MAX_OWNER_FILES", 1_000, String::toIntOrNull),
                maxTotalBytes = parsed("MAX_TOTAL_BYTES", 100_000_000_000L, String::toLongOrNull),
                maxTotalFiles = parsed("MAX_TOTAL_FILES", 100_000, String::toIntOrNull),
                voice = AttachmentVoiceConfig(
                    sttKey = value("MEDIA_API_KEY"),
                    sttEndpoint = value("STT_ENDPOINT") ?: AttachmentVoiceConfig.DEFAULT_ENDPOINT,
                    sttModel = value("STT_MODEL") ?: AttachmentVoiceConfig.DEFAULT_MODEL,
                    ttsEndpoint = value("TTS_ENDPOINT"),
                    ttsVoice = value("TTS_VOICE") ?: "joy",
                ),
                saveBudget = AttachmentSaveBudget(
                    maxExecutionSaves = parsed("MAX_EXECUTION_SAVES", defaults.maxExecutionSaves, String::toIntOrNull),
                    maxExecutionSaveBytes = parsed("MAX_EXECUTION_SAVE_BYTES", defaults.maxExecutionSaveBytes, String::toLongOrNull),
                    maxOwnerSavesPer24h = parsed("MAX_OWNER_SAVES_PER_24H", defaults.maxOwnerSavesPer24h, String::toIntOrNull),
                    maxOwnerSaveBytesPer24h = parsed("MAX_OWNER_SAVE_BYTES_PER_24H", defaults.maxOwnerSaveBytesPer24h, String::toLongOrNull),
                ),
            )
        }
    }
}
