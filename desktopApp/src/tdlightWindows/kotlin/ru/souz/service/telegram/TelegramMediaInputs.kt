package ru.souz.service.telegram

import it.tdlight.jni.TdApi

internal fun telegramLocalPhoto(path: String): TdApi.InputMessagePhoto =
    TdApi.InputMessagePhoto(
        TdApi.InputPhoto(TdApi.InputFileLocal(path), null, null, null, 0, 0),
        null,
        false,
        null,
        false,
    )

internal fun telegramLocalDocument(path: String, caption: TdApi.FormattedText?): TdApi.InputMessageDocument =
    TdApi.InputMessageDocument(TdApi.InputDocument(TdApi.InputFileLocal(path), null, false), caption)
