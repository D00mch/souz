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
    fun `inline camera image has its own bounded budget across messages`() {
        val prefix = "data:image/png;base64,"
        val image = prefix + "A".repeat(7_000_000 - prefix.length)
        val message = LLMRequest.Message(LLMMessageRole.user, "frame", attachments = listOf(image))
        val request = LLMRequest.Chat(messages = listOf(message, message))
        HookLlmBudget.checkRequestSize(request)
        reject(request.copy(messages = listOf(message, message.copy(attachments = listOf(image + "A")))))
    }

    @Test
    fun `control JSON includes text and ordinary attachments at their UTF-8 size`() {
        val message = LLMRequest.Message(LLMMessageRole.user, "событие", attachments = listOf("file-reference"))
        val empty = LLMRequest.Chat(messages = listOf(message))
        val padding = "x".repeat(131_072 - postgresStorageMapper.writeValueAsBytes(empty).size)
        val full = message.copy(content = message.content + padding)
        HookLlmBudget.checkRequestSize(empty.copy(messages = listOf(full)))
        reject(empty.copy(messages = listOf(full.copy(content = full.content + "я"))))
        reject(empty.copy(messages = listOf(message.copy(attachments = listOf("reference" + "x".repeat(131_072))))))
    }

    private fun reject(request: LLMRequest.Chat) {
        assertEquals("hook_llm_input_limit", assertFailsWith<BackendV1Exception> {
            HookLlmBudget.checkRequestSize(request)
        }.code)
    }
}
