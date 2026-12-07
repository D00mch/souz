package ru.souz.backend.client

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

data class OrionTurnRequest(
    val requestId: String,
    val payload: MessageSubmitPayload,
    val threadId: String? = null,
)

data class OrionHistoryRequest(val requestId: String, val payload: HistoryAppendPayload)

data class OrionCancelRequest(val requestId: String, val reason: String? = null)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class OrionDeliveryEvent(
    val eventId: String,
    val type: String,
    val chatId: UUID,
    val threadId: UUID,
    val requestId: String,
    val deviceId: String,
    val payload: JsonNode,
    val order: Long? = null,
)
