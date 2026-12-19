package ru.souz.tool.browser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException
import ru.souz.llms.ToolInvocationMeta
import ru.souz.tool.BadInputException
import ru.souz.tool.FewShotExample
import ru.souz.tool.InputParamDescription
import ru.souz.tool.ReturnParameters
import ru.souz.tool.ReturnProperty
import ru.souz.tool.ToolSetup

internal class ToolWindowsBrowserInfo(
    private val browser: BrowserType,
    private val profiles: WindowsChromiumProfiles,
) : ToolSetup<ToolWindowsBrowserInfo.Input> {
    // The tool schema uses enum names verbatim. Keep the same values as ChromeInfo and SafariInfo.
    @Suppress("EnumEntryName")
    enum class InfoType { history, bookmarks }

    data class Input(
        @InputParamDescription("Select history or bookmarks")
        val type: InfoType,
        @InputParamDescription("Maximum results, from 1 to 250")
        val count: Int = 50,
    )

    override val name = if (browser == BrowserType.EDGE) "EdgeInfo" else "ChromeInfo"
    override val description = "Reads web history or bookmarks in the most recently used ${browser.prettyName} profile."
    override val fewShotExamples = listOf(
        FewShotExample("Show my ${browser.prettyName} bookmarks", mapOf("type" to InfoType.bookmarks)),
    )
    override val returnParameters = ReturnParameters(
        properties = mapOf("result" to ReturnProperty("string", "Matching entries")),
    )

    override fun invoke(input: Input, meta: ToolInvocationMeta): String {
        if (input.count !in 1..250) throw BadInputException("Count must be between 1 and 250.")
        return when (input.type) {
            InfoType.history -> try {
                profiles.history(browser, input.count)
            } catch (e: SQLiteException) {
                if (e.resultCode != SQLiteErrorCode.SQLITE_BUSY && e.resultCode != SQLiteErrorCode.SQLITE_LOCKED) throw e
                throw BadInputException("${browser.prettyName} history is busy. Try again after closing the browser.")
            }
            InfoType.bookmarks -> profiles.bookmarks(browser, input.count)
        }
    }

    override suspend fun suspendInvoke(input: Input, meta: ToolInvocationMeta): String =
        withContext(Dispatchers.IO) { invoke(input, meta) }
}
