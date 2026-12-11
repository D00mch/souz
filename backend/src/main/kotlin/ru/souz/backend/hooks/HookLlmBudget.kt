package ru.souz.backend.hooks

import java.util.UUID
import ru.souz.backend.storage.postgres.postgresStorageMapper
import ru.souz.llms.LLMRequest
import ru.souz.llms.runtime.ImageSource

internal suspend fun HookStore.budgetFor(userId: String, executionId: String?): HookLlmBudget? =
    executionId?.let { find(userId, UUID.fromString(it)) }?.let { HookLlmBudget(it, this) }

/** Applied at the execution API, including retries, nested tools and resumed options. */
internal class HookLlmBudget(
    private val receipt: HookReceipt,
    private val store: HookStore,
) {
    fun limitRequest(request: LLMRequest.Chat): LLMRequest.Chat {
        checkRequestSize(request)
        return request.copy(maxTokens = request.maxTokens.takeIf { it > 0 }?.coerceAtMost(4096) ?: 4096)
    }

    suspend fun recordUsage(tokens: Int) {
        store.recordTokens(receipt.id, tokens)
    }

    suspend fun reserveCall() {
        store.reserveLlmCall(receipt)
    }

    companion object {
        private val imagePrefixes = ImageSource.MIME_TYPES.joinToString("|") { Regex.escape("data:$it;base64,") }
        private val inlineImage = Regex("($imagePrefixes)[A-Za-z0-9+/]++={0,2}")

        internal fun checkRequestSize(request: LLMRequest.Chat) {
            var imageBytes = 0L
            val control = request.copy(messages = request.messages.map { message ->
                val attachments = message.attachments ?: return@map message
                message.copy(attachments = attachments.map { url ->
                    inlineImage.matchEntire(url)?.let { image ->
                        imageBytes += url.length // The matched data URL is ASCII.
                        image.groupValues[1]
                    } ?: url
                })
            })
            if (imageBytes > 14_000_000 || postgresStorageMapper.writeValueAsBytes(control).size > 131_072) {
                throw hookError(429, "hook_llm_input_limit")
            }
        }
    }
}
