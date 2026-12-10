package ru.souz.backend.hooks

import java.util.UUID
import ru.souz.backend.llm.quota.ExecutionQuotaManager
import ru.souz.backend.storage.postgres.postgresStorageMapper
import ru.souz.llms.LLMRequest
import ru.souz.llms.LlmProvider
import ru.souz.llms.runtime.ImageSource

internal suspend fun HookStore.budgetFor(userId: String, executionId: String?, quotas: ExecutionQuotaManager): HookLlmBudget? =
    executionId?.let { find(userId, UUID.fromString(it)) }?.let { HookLlmBudget(it, this, quotas) }

/** Applied at the execution API, including retries, nested tools and resumed options. */
internal class HookLlmBudget(
    private val receipt: HookReceipt,
    private val store: HookStore,
    private val quotas: ExecutionQuotaManager,
) {
    fun limitRequest(request: LLMRequest.Chat): LLMRequest.Chat {
        checkRequestSize(request)
        return request.copy(maxTokens = request.maxTokens.takeIf { it > 0 }?.coerceAtMost(4096) ?: 4096)
    }

    suspend fun recordUsage(tokens: Int) {
        store.recordTokens(receipt.id, tokens)
        quotas.recordTokenUsage(receipt.userId, tokens)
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

        suspend fun <T> withProviderCall(budget: HookLlmBudget?, provider: LlmProvider, call: suspend () -> T): T {
            if (budget == null) return call()
            return budget.quotas.withProviderPermit(provider) {
                budget.quotas.checkRequestRate(budget.receipt.userId)
                budget.quotas.checkTokenQuota(budget.receipt.userId)
                budget.store.reserveLlmCall(budget.receipt)
                call()
            }
        }
    }
}
