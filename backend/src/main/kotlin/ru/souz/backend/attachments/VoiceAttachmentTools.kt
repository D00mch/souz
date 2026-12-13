package ru.souz.backend.attachments

import ru.souz.llms.*

internal fun AttachmentVoice.transcriptionTool() = voiceTool(
    "TranscribeAttachment", "fileId", "Read the transcript of an owned audio file or transcribe it.",
) { name, meta, id -> toolMessage(name, mapOf("fileId" to id, "transcript" to transcribe(meta, id))) }

internal fun AttachmentVoice.synthesisTool() = voiceTool(
    "SynthesizeVoice", "text", "Create an Orion voice file from up to 4000 UTF-16 units. To send it, use AttachFileToReply with its fileId and presentation=voice.",
) { name, meta, text ->
    val file = synthesize(meta, text)
    toolMessage(name, file, files = listOf(file))
}

private fun voiceTool(
    name: String, parameter: String, description: String,
    action: suspend (String, ToolInvocationMeta, String) -> LLMRequest.Message,
) = object : LLMToolSetup {
    override val fn = LLMRequest.Function(name, description,
        LLMRequest.Parameters("object", mapOf(parameter to LLMRequest.Property("string")), listOf(parameter)))

    override suspend fun invoke(functionCall: LLMResponse.FunctionCall) = invoke(functionCall, ToolInvocationMeta.localDefault())

    override suspend fun invoke(functionCall: LLMResponse.FunctionCall, meta: ToolInvocationMeta) = attachmentToolResult(name) {
        val value = functionCall.arguments[parameter] as? String ?: throw AttachmentException("attachment_invalid_arguments")
        action(name, meta, value)
    }
}
