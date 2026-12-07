package ru.souz.backend.client

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonProperty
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
    @get:JsonUnwrapped val result: ClientRestResult,
    val order: Long? = null,
) {
    @Suppress("unused") // Serialized in the webhook payload.
    @get:JsonProperty("isFinal")
    val isFinal: Boolean get() = order == null
}

internal data class ClientDeliveryTarget(val chatId: UUID, val turnId: UUID, val integrationId: String)
internal data class ClientDeliveryClaim(
    val threadId: UUID,
    val event: ClientRestEvent,
    val attempt: Int,
    val integrationId: String,
)
