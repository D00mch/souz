package ru.souz.tool.textReplace

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import ru.souz.llms.ToolInvocationMeta

import ru.souz.tool.FewShotExample
import ru.souz.tool.ReturnParameters
import ru.souz.tool.ReturnProperty
import ru.souz.tool.ToolRunBashCommand
import ru.souz.tool.ToolSetup
import java.awt.Toolkit
import java.util.UUID

class ToolTextUnderSelection(
    private val bash: ToolRunBashCommand,
    private val toolGetClipboard: ToolGetClipboard,
    private val prepareWindowsCopy: (() -> (() -> Unit))? = null,
) : ToolSetup<ToolTextUnderSelection.Input> {
    object Input

    override val name: String = "TextUnderSelection"
    override val description: String = "A tool to provide text user selected"
    override val fewShotExamples = listOf(FewShotExample(request = "Перепиши выбранный текст", params = emptyMap()))
    override val returnParameters: ReturnParameters = ReturnParameters(
        properties = mapOf("result" to ReturnProperty("string", "The selected text in quotes")),
    )

    override fun invoke(input: Input, meta: ToolInvocationMeta): String = ClipboardTransactions.run {
        getDataFromSelectionWithKeys(meta)
    }

    private fun getDataFromSelectionWithKeys(meta: ToolInvocationMeta): String {
        val dispatch: () -> Unit = prepareWindowsCopy?.invoke() ?: { bash.apple(SCRIPT) }
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        val marker = "SOUZ_SELECTION_MARKER_${UUID.randomUUID()}"

        return ClipboardTransactions.withTemporaryText(clipboard, marker) { readSelection(meta, marker, dispatch) }
    }

    private fun readSelection(meta: ToolInvocationMeta, marker: String, dispatch: () -> Unit): String {
        var copySettled = false
        return try {
            dispatch()

            repeat(COPY_RETRY_ATTEMPTS) {
                Thread.sleep(COPY_RETRY_DELAY_MS)
                val current = toolGetClipboard.invoke(ToolGetClipboard.Input, meta)
                if (current == NO_SELECTION_ERROR) return@repeat
                if (current != marker) {
                    copySettled = true
                    return current
                }
            }

            copySettled = true
            NO_SELECTION_ERROR
        } finally {
            // Copy can still complete after interruption of dispatch or clipboard polling.
            if (!copySettled) ClipboardTransactions.settle(COPY_RETRY_ATTEMPTS * COPY_RETRY_DELAY_MS)
        }
    }

    private companion object {
        private const val NO_SELECTION_ERROR = "Error: \"Nothing in selection\""
        private const val COPY_RETRY_ATTEMPTS = 8
        private const val COPY_RETRY_DELAY_MS = 30L
    }

    override suspend fun suspendInvoke(input: Input, meta: ToolInvocationMeta): String =
        runInterruptible(Dispatchers.IO) { invoke(input, meta) }
}

private const val SCRIPT = """tell application "System Events"
	keystroke "c" using command down
end tell"""
