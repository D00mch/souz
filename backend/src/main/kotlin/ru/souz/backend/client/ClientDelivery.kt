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
    val turnId: UUID,
    val isFinal: Boolean,
    val text: String? = null,
    val attachments: List<ClientAttachment>? = null,
    val error: String? = null,
    val order: Long? = null,
) {
    constructor(turnId: UUID, result: ClientRestResult) : this(turnId, true, result.text, result.attachments, result.error)
}

internal data class ClientDeliveryTarget(val chatId: UUID, val turnId: UUID, val integrationId: String)
internal data class ClientDeliveryClaim(
    val threadId: UUID,
    val event: ClientRestEvent,
    val attempt: Int,
    val integrationId: String,
)
internal data class ClientRestSavedResult(val result: ClientRestResult?)
