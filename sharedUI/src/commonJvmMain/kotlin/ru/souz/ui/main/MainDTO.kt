package ru.souz.ui.main

import ru.souz.agent.state.AgentContext
import ru.souz.ambient.AmbientModeState
import ru.souz.llms.DEFAULT_MAX_TOKENS
import ru.souz.ui.VMEvent
import ru.souz.ui.VMSideEffect
import ru.souz.ui.VMState
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMModel
import ru.souz.tool.files.ToolModifyApplyStatus
import ru.souz.tool.files.ToolModifySelectionAction
import ru.souz.ui.common.LocalModelDownloadPromptUi
import ru.souz.ui.common.LocalModelDownloadStateUi
import ru.souz.ui.main.search.ChatSearchState

/**
 * Chat message for the chat mode.
 */
data class FinderPathItem(
    val path: String,
    val displayName: String,
    val isDirectory: Boolean,
)

enum class ChatAttachmentType {
    DOCUMENT,
    IMAGE,
    PDF,
    SPREADSHEET,
    VIDEO,
    AUDIO,
    ARCHIVE,
    OTHER,
}

data class ChatAttachedFile(
    val path: String,
    val displayName: String,
    val sizeBytes: Long,
    val type: ChatAttachmentType,
    val thumbnailBytes: ByteArray? = null,
)

data class ChatMessage(
    val text: String,
    val isUser: Boolean,
    val isVoice: Boolean = false,
    val agentActions: List<String> = emptyList(),
    val toolModifyReview: ToolModifyReviewUi? = null,
    val attachedFiles: List<ChatAttachedFile> = emptyList(),
    val finderPaths: List<FinderPathItem> = emptyList(),
    val timestamp: Long = System.currentTimeMillis(),
    val id: String = java.util.UUID.randomUUID().toString()
)

data class ToolModifyReviewUi(
    val items: List<ToolModifyReviewItemUi>,
    val isResolved: Boolean = false,
    val summary: String? = null,
)

data class ToolModifyReviewItemUi(
    val id: Long,
    val path: String,
    val patchPreview: String,
    val selected: Boolean = true,
    val status: ToolModifyApplyStatus? = null,
    val warning: String? = null,
)

data class ToolPermissionDialogData(
    val requestId: Long,
    val description: String,
    val params: Map<String, String>,
)

data class SelectionDialogData(
    val sourceId: String,
    val requestId: Long,
    val title: String,
    val message: String,
    val confirmText: String,
    val cancelText: String,
    val candidates: List<SelectionDialogCandidateUi>,
)

data class SelectionDialogCandidateUi(
    val id: Long,
    val title: String,
    val badge: String?,
    val meta: String?,
    val preview: String?,
)

data class AmbientSuggestionUiModel(
    val id: String,
    val taskText: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
) {
    fun remainingFraction(nowMs: Long): Float {
        val totalMs = expiresAtMs - createdAtMs
        if (totalMs <= 0L) return 0f
        return ((expiresAtMs - nowMs).toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
    }
}

data class ChatInputSubmissionFeedback(
    val revision: Long = 0L,
    val input: String = "",
    val accepted: Boolean = false,
)

data class PendingVoiceInputDraft(
    val text: String,
    val token: Long,
    val submitAsVoice: Boolean,
)

internal data class PendingChatInputSubmission(
    val input: String,
    val afterRevision: Long,
)

internal fun ChatInputSubmissionFeedback.acceptanceFor(
    pending: PendingChatInputSubmission,
): Boolean? = accepted.takeIf {
    revision > pending.afterRevision && input == pending.input
}

/**
 * State for the main screen that mirrors the floating glass panel experience.
 */
data class MainState(
    val displayedText: String = "",
    val isListening: Boolean = false,
    val statusMessage: String = "",
    val agentActions: List<String> = emptyList(),
    val lastText: String? = null,
    val lastKnownAgentContext: AgentContext<String>? = null,
    val userExpectCloseOnX: Boolean = false,
    val isProcessing: Boolean = false,
    val supportsActiveRunInput: Boolean = false,
    val chatInputSubmissionFeedback: ChatInputSubmissionFeedback = ChatInputSubmissionFeedback(),
    val agentHistory: List<LLMRequest.Message> = emptyList(),
    val isThinkingPanelOpen: Boolean = false,
    val chatMessages: List<ChatMessage> = emptyList(),
    val chatStartTip: String = "",
    val chatSessionId: Long = 0L, // need this so local draft resets reliably when conversation resets.
    val selectedModel: String = LLMModel.Max.alias,
    val availableModelAliases: List<String> = listOf(LLMModel.Max.alias),
    val availableModelLabels: Map<String, String> = emptyMap(),
    val selectedContextSize: Int = DEFAULT_MAX_TOKENS,
    val isSpeaking: Boolean = false,
    val isAwaitingToolReview: Boolean = false,
    val showNewChatDialog: Boolean = false,
    val toolPermissionDialog: ToolPermissionDialogData? = null,
    val selectionDialog: SelectionDialogData? = null,
    val localModelDownloadPrompt: LocalModelDownloadPromptUi? = null,
    val localModelDownloadState: LocalModelDownloadStateUi? = null,
    val attachedFiles: List<ChatAttachedFile> = emptyList(),
    val pendingVoiceInputDraft: PendingVoiceInputDraft? = null,
    val chatSearch: ChatSearchState = ChatSearchState(),
    val ambientMode: AmbientModeState = AmbientModeState(),
    val ambientSuggestions: List<AmbientSuggestionUiModel> = emptyList(),
    val isSandboxed: Boolean = false,
    val voiceInputShortcutLabel: String? = null,
    val voiceInputDisabledReason: String? = null,
) : VMState {

    companion object {
        fun randomStatusTip(): String = ""
    }
}

sealed interface MainEvent : VMEvent {
    data object StartListening : MainEvent
    data object StopListening : MainEvent
    data object RequestNewConversation : MainEvent
    data object ConfirmNewConversation : MainEvent
    data object DismissNewConversationDialog : MainEvent
    data object ClearContext : MainEvent
    data object StopSpeech : MainEvent
    data object UserPressStop : MainEvent
    data object ShowLastText : MainEvent
    data object ToggleThinkingPanel : MainEvent
    data class UpdateChatModel(val model: String) : MainEvent
    data object ConfirmLocalModelDownload : MainEvent
    data object CancelLocalModelDownload : MainEvent
    data class UpdateChatContextSize(val size: Int) : MainEvent
    data object PickChatAttachments : MainEvent
    data class AttachDroppedFiles(val paths: List<String>) : MainEvent
    data class RemoveChatAttachment(val path: String) : MainEvent
    data class SendChatMessage(
        val text: String,
        val isVoice: Boolean = false,
    ) : MainEvent
    data class OpenPath(val path: String) : MainEvent
    data class UpdateChatSearchQuery(val query: String) : MainEvent
    data object SelectNextChatSearchResult : MainEvent
    data object SelectPreviousChatSearchResult : MainEvent
    data object RefreshSettings : MainEvent
    data class ToggleToolModifyReviewSelection(val messageId: String, val itemId: Long) : MainEvent
    data class ResolveToolModifyReview(val messageId: String, val action: ToolModifySelectionAction) : MainEvent
    data class ApproveToolPermission(val requestId: Long) : MainEvent
    data class RejectToolPermission(val requestId: Long) : MainEvent
    data class SelectApprovalCandidate(val sourceId: String, val requestId: Long, val candidateId: Long) : MainEvent
    data class CancelSelectionDialog(val sourceId: String, val requestId: Long) : MainEvent
    data object ToggleAmbientMode : MainEvent
    data class AcceptAmbientSuggestion(val id: String) : MainEvent
    data class RejectAmbientSuggestion(val id: String) : MainEvent
    data class DismissAmbientSuggestion(val id: String) : MainEvent
}

sealed interface MainEffect : VMSideEffect {
    data class ShowError(val message: String) : MainEffect
    object Hide : MainEffect
}
