package ru.souz.backend.client

import com.fasterxml.jackson.annotation.JsonInclude
import java.util.UUID

@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class ClientRestResult(
    val text: String? = null,
    val attachments: List<ClientAttachment>? = null,
    val error: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class ClientRestEvent(
    val chatId: UUID,
    val isFinal: Boolean,
    val text: String? = null,
    val attachments: List<ClientAttachment>? = null,
    val error: String? = null,
    val order: Long? = null,
) {
    constructor(chatId: UUID, result: ClientRestResult) : this(chatId, true, result.text, result.attachments, result.error)
}

internal data class ClientDeliveryTarget(val chatId: UUID, val requestKey: UUID, val integrationId: String)
internal data class ClientDeliveryClaim(
    val threadId: UUID,
    val deliveryKey: UUID,
    val event: ClientRestEvent,
    val attempt: Int,
    val integrationId: String,
)
