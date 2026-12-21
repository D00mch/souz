package ru.souz.tool.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.souz.llms.ToolInvocationMeta
import ru.souz.tool.*
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.*

class ToolTakeScreenshot(
    private val bash: ToolRunBashCommand,
    private val captureOnWindows: ((String) -> Path)? = null,
) : ToolSetup<ToolTakeScreenshot.Input> {

    data class Input(
        @InputParamDescription("Optional name suffix for the screenshot file")
        val nameSuffix: String = ""
    )

    override val name: String = "TakeScreenshot"
    override val description: String =
        "Takes an instant screenshot of ${if (captureOnWindows != null) "all screens" else "the main screen"} " +
            "and saves it to the Desktop. Returns the path to the saved file so it can be inspected with ViewImage."

    override val fewShotExamples = listOf(
        FewShotExample(
            request = "Сделай скриншот",
            params = mapOf("nameSuffix" to "")
        ),
        FewShotExample(
            request = "Заскринь экран",
            params = mapOf("nameSuffix" to "evidence")
        ),
    )

    override val returnParameters = ReturnParameters(
        properties = mapOf(
            "result" to ReturnProperty("string", "Path to the saved screenshot. Pass it to ViewImage to analyze the screenshot contents.")
        )
    )

    override fun invoke(input: Input, meta: ToolInvocationMeta): String {
        val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss").format(Date())
        
        // Strict sanitization: ensure suffix only contains alphanumeric characters, underscores, or hyphens
        val safeSuffix = if (input.nameSuffix.isNotBlank()) {
            val sanitized = input.nameSuffix.replace(Regex("[^a-zA-Z0-9_-]"), "")
            if (sanitized.isBlank()) "" else "_$sanitized"
        } else ""

        val filePrefix = "Screenshot_$timestamp$safeSuffix"
        captureOnWindows?.let { return "Screenshot saved to: ${it(filePrefix)}" }

        val fileName = "$filePrefix.png"
        val homeDir = System.getProperty("user.home")
        val desktopPath = "$homeDir/Desktop/$fileName"
        
        // Use argument passing to avoid shell injection
        bash.sh("screencapture -x \"$1\"", desktopPath)
        
        return "Screenshot saved to: $desktopPath"
    }

    override suspend fun suspendInvoke(input: Input, meta: ToolInvocationMeta): String =
        if (captureOnWindows != null) withContext(Dispatchers.IO) { invoke(input, meta) } else invoke(input, meta)
}
