package ru.souz.backend.attachments

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import ru.souz.backend.config.BackendConfigSource

class AttachmentStorageConfigTest {
    @Test
    fun `storage is absent without endpoint and configured through environment or properties`() {
        assertNull(AttachmentStorageConfig.load(source(emptyMap())))
        for (properties in listOf(false, true)) {
            val config = assertNotNull(AttachmentStorageConfig.load(source(settings, properties)))
            assertEquals("http://localhost:9000", config.endpoint)
            assertEquals("souz-files", config.bucket)
            assertEquals(20_000_000, config.maxFileBytes)
            assertEquals(true, config.pathStyleAccess)
            assertEquals(16, config.maxConcurrentUploads)
            assertEquals(AttachmentSaveBudget(), config.saveBudget)
            assertEquals(1_000_000_000L, config.maxOwnerBytes)
            assertEquals(1_000, config.maxOwnerFiles)
            assertEquals(100_000_000_000L, config.maxTotalBytes)
            assertEquals(100_000, config.maxTotalFiles)
            assertFalse(config.toString().contains("test-secret"))
            val configured = settings + mapOf(
                "MAX_EXECUTION_SAVES" to "9",
                "MAX_EXECUTION_SAVE_BYTES" to "3000000",
                "MAX_OWNER_SAVES_PER_24H" to "19",
                "MAX_OWNER_SAVE_BYTES_PER_24H" to "3000000000",
            )
            assertEquals(AttachmentSaveBudget(9, 3_000_000, 19, 3_000_000_000),
                assertNotNull(AttachmentStorageConfig.load(source(configured, properties))).saveBudget)
            val quotas = assertNotNull(AttachmentStorageConfig.load(source(settings + mapOf(
                "MAX_OWNER_BYTES" to "2000000000", "MAX_OWNER_FILES" to "42",
                "MAX_TOTAL_BYTES" to "4000000000", "MAX_TOTAL_FILES" to "84",
            ), properties)))
            assertEquals(2_000_000_000L, quotas.maxOwnerBytes)
            assertEquals(42, quotas.maxOwnerFiles)
            assertEquals(4_000_000_000L, quotas.maxTotalBytes)
            assertEquals(84, quotas.maxTotalFiles)
        }
    }

    @Test
    fun `invalid settings fail without leaking credentials or invalid values`() {
        assertFailsWith<IllegalArgumentException> { AttachmentStorageConfig.load(source(settings - "S3_BUCKET")) }
        for ((key, value) in listOf(
            "S3_ENDPOINT" to "http://user:test-secret@localhost:9000",
            "S3_ENDPOINT" to "http://localhost/test-secret with spaces",
            "S3_SECRET_KEY" to "",
            "MAX_FILE_BYTES" to "0",
            "MAX_FILE_BYTES" to "100000001",
            "MAX_FILE_BYTES" to "invalid",
            "MAX_CONCURRENT_UPLOADS" to "0",
            "MAX_CONCURRENT_UPLOADS" to "1001",
            "MAX_CONCURRENT_UPLOADS" to "invalid",
            "MAX_EXECUTION_SAVES" to "0",
            "MAX_EXECUTION_SAVE_BYTES" to "-1",
            "MAX_OWNER_SAVES_PER_24H" to "invalid",
            "MAX_OWNER_SAVE_BYTES_PER_24H" to "9223372036854775808",
            "MAX_OWNER_BYTES" to "0",
            "MAX_OWNER_FILES" to "-1",
            "MAX_TOTAL_BYTES" to "9223372036854775808",
            "MAX_TOTAL_FILES" to "invalid",
            "STT_ENDPOINT" to "https://example.org/transcribe?key=test-secret",
            "TTS_ENDPOINT" to "http://user:test-secret@orion/speech",
            "TTS_VOICE" to "invalid",
            "S3_PATH_STYLE" to "invalid",
            "S3_BUCKET" to "INVALID",
            "S3_BUCKET" to "",
            "S3_BUCKET" to "ab",
            "S3_BUCKET" to "a/b",
            "S3_BUCKET" to "a..b",
        )) {
            val error = assertFailsWith<IllegalArgumentException> {
                AttachmentStorageConfig.load(source(settings + (key to value)))
            }
            assertFalse(error.stackTraceToString().contains("test-secret"))
        }
    }

    private fun source(values: Map<String, String>, properties: Boolean = false) = object : BackendConfigSource {
        override fun env(key: String): String? = if (properties) null else values[key.removePrefix("SOUZ_ATTACHMENTS_")]
        override fun property(key: String): String? =
            if (properties) values[key.removePrefix("souz.attachments.").uppercase()] else null
    }

    private val settings = mapOf(
        "S3_ENDPOINT" to "http://localhost:9000",
        "S3_BUCKET" to "souz-files",
        "S3_ACCESS_KEY" to "test-access",
        "S3_SECRET_KEY" to "test-secret",
    )
}
