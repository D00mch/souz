package ru.souz.service.telegram

import it.tdlight.jni.TdApi

internal fun telegramSendMessage(chatId: Long, content: TdApi.InputMessageContent): TdApi.SendMessage =
    TdApi.SendMessage().apply {
        this.chatId = chatId
        inputMessageContent = content
    }
