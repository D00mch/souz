package ru.souz.backend.hooks

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.storage.postgres.postgresStorageMapper
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest

class HookLlmBudgetTest {
    @Test
    fun `PNG JPEG and WebP share one image budget across messages`() {
        val pixels = "A".repeat(4_666_644)
        val png = "data:image/png;base64,$pixels"
        val jpeg = "data:image/jpeg;base64,$pixels"
        val webp = "data:image/webp;base64,$pixels"
        val first = LLMRequest.Message(LLMMessageRole.user, "first frame", attachments = listOf(png))
        val next = LLMRequest.Message(LLMMessageRole.user, "next frames", attachments = listOf(jpeg, webp))

        assertEquals(14_000_000, png.length + jpeg.length + webp.length)
        HookLlmBudget.checkRequestSize(LLMRequest.Chat(messages = listOf(first, next)))
        // The JPEG prefix is one byte longer than the PNG prefix for the same Base64 payload.
        reject(LLMRequest.Chat(messages = listOf(first.copy(attachments = listOf(jpeg)), next)))
    }

    @Test
    fun `control JSON includes text and ordinary attachments at their UTF-8 size`() {
        val message = LLMRequest.Message(LLMMessageRole.user, "событие", attachments = listOf("file-reference"))
        val empty = LLMRequest.Chat(messages = listOf(message))
        val padding = "x".repeat(131_072 - postgresStorageMapper.writeValueAsBytes(empty).size)
        val full = message.copy(content = message.content + padding)
        HookLlmBudget.checkRequestSize(empty.copy(messages = listOf(full)))
        reject(empty.copy(messages = listOf(full.copy(content = full.content + "я"))))
        for (reference in listOf("file-reference", "data:image/jpeg;base64,")) {
            val nonAscii = reference + "я".repeat(65_536)
            reject(empty.copy(messages = listOf(message.copy(attachments = listOf(nonAscii)))))
        }
    }

    private fun reject(request: LLMRequest.Chat) {
        assertEquals("hook_llm_input_limit", assertFailsWith<BackendV1Exception> {
            HookLlmBudget.checkRequestSize(request)
        }.code)
    }
}
