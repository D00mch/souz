package ru.souz.agent.spi

import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMRequest

/** Projects request-local host content before admission and compaction. Stored history keeps its references. */
fun interface ChatInputPreparation {
    suspend fun prepareInput(request: LLMRequest.Chat): LLMRequest.Chat
}

internal suspend fun LLMChatAPI.prepareInputForModel(request: LLMRequest.Chat): LLMRequest.Chat =
    (this as? ChatInputPreparation)?.prepareInput(request) ?: request
