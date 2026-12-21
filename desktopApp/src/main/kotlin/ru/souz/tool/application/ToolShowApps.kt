package ru.souz.tool.application

import ru.souz.llms.ToolInvocationMeta

import com.fasterxml.jackson.annotation.JsonProperty
import ru.souz.llms.restJsonMapper
import ru.souz.tool.*
import ru.souz.runtime.files.FilesToolUtil

class ToolShowApps(
    private val filesToolUtil: FilesToolUtil,
    private val bash: ToolRunBashCommand = ToolRunBashCommand,
    private val windowsApplications: WindowsApplications? = null,
) : ToolSetup<ToolShowApps.Input> {

    data class Input(
        @InputParamDescription("What apps to show")
        val state: AppState,
    )

    enum class AppState { installed, running, }

    override val name: String = "ShowApps"
    override val description: String = if (windowsApplications != null) {
        "Shows installed apps or processes with visible, titled windows. Running entries include the process ID."
    } else "Shows installed or running (launched) apps"
    override val fewShotExamples: List<FewShotExample> = listOf(
        FewShotExample(
            request = "Покажи список открытых приложений",
            params = mapOf("state" to AppState.running)
        ),
        FewShotExample(
            request = "Покажи список установленных приложений",
            params = mapOf("state" to AppState.installed)
        ),
    )
    override val returnParameters: ReturnParameters = ReturnParameters(
        properties = mapOf(
            "result" to ReturnProperty("string", """JSON of apps like:
```json
[{
  "app-bundle-id" : "com.google.Chrome",
  "app-name" : "Google Chrome",
  "app-pid" : 54353
}]
```
The "app-pid" only returned for running apps with `${AppState.running}` input. On Windows, the "app-bundle-id" contains the installed Shell ID or the running process's executable path.
            """.trimMargin())
        )
    )

    override fun invoke(input: Input, meta: ToolInvocationMeta): String {
        windowsApplications?.let { apps ->
            val entries = when (input.state) {
                AppState.installed -> apps.installed()
                AppState.running -> apps.running()
            }
            return restJsonMapper.writeValueAsString(entries)
        }
        return showMacApps(input.state)
    }

    private fun showMacApps(state: AppState): String = when (state) {
        AppState.installed -> {
            val script = filesToolUtil.resourceAsText("scripts/show_installed_apps.sh")
            val appsLines = ToolRunBashCommand.sh(script)
                .lines()
                .map { line ->
                    val (bundleId, appName) = line.split(" ", limit = 2)
                    Result(bundleId, appName)
                }
            restJsonMapper.writeValueAsString(appsLines)
        }

        AppState.running -> {
            val result = bash.apple(
               """
               tell application "System Events"
                set appNames to name of (application processes where background only is false)
               end tell
               set AppleScript's text item delimiters to linefeed
               set out to appNames as text
               set AppleScript's text item delimiters to ""
               return out
               """.trimIndent()
            )
            result.lines().joinToString(prefix = "[", postfix = "]", separator = ",") { it }
        }
    }

    override suspend fun suspendInvoke(input: Input, meta: ToolInvocationMeta): String = invoke(input, meta)
}

private data class Result(
    @field:JsonProperty("app-bundle-id") val appBundleId: String,
    @field:JsonProperty("app-name") val appName: String,
)
