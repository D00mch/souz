package ru.souz.backend.client

import java.util.UUID

internal data class ConversationTurn(
    val id: String,
    val threadId: UUID?,
    val device: ClientDevice,
    val text: RecognizedTextContent?,
    val metadata: ClientRequestMeta?,
    val attachments: List<ClientAttachment>,
    val history: List<HistoryAppendPayload> = emptyList(),
)

internal data class ConversationReceipt(val threadId: UUID? = null, val error: String? = null)

internal const val REST_TURN = "rest.turn"
internal const val REST_CANCEL = "rest.cancel"
