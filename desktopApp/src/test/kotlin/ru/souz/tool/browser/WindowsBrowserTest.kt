package ru.souz.tool.browser

import com.sun.jna.platform.win32.WinUser
import io.mockk.mockk
import org.junit.jupiter.api.io.TempDir
import ru.souz.db.DesktopDataExtractor
import ru.souz.db.StorredType
import ru.souz.di.DesktopAgentRuntimeEnvironment
import ru.souz.llms.ToolInvocationMeta
import ru.souz.service.keys.HotKey
import ru.souz.tool.BadInputException
import java.awt.event.KeyEvent
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WindowsBrowserTest {
    @TempDir
    lateinit var temp: Path
    private val meta = ToolInvocationMeta.localDefault()

    @Test
    fun usesKnownWindowsDefaultAssociations() {
        assertEquals(BrowserType.CHROME, windowsBrowserFromProgId("ChromeHTML"))
        assertEquals(BrowserType.EDGE, windowsBrowserFromProgId("msedgehtm"))
        assertEquals(BrowserType.OTHER, windowsBrowserFromProgId("FirefoxURL-1234"))
        assertEquals(BrowserType.UNKNOWN, windowsBrowserFromProgId(null))
        assertEquals(
            "Microsoft Edge",
            DesktopAgentRuntimeEnvironment(Locale.US) { windowsBrowserFromProgId("MSEdgeHTM") }.defaultBrowserDisplayName,
        )
    }

    @Test
    fun opensOnlyHttpLinksThroughWindowsShell() {
        val opened = mutableListOf<URI>()
        val tool = ToolCreateNewBrowserTab(mockk(), openWindowsUrl = { opened.add(it) })
        assertEquals("Done", tool.invoke(ToolCreateNewBrowserTab.Input("https://example.test/path?x=1&y=2"), meta))
        for (value in listOf("file:///C:/test", "javascript:alert(1)", "https://", "https://test site")) {
            assertFailsWith<BadInputException> { tool.invoke(ToolCreateNewBrowserTab.Input(value), meta) }
        }
        assertEquals(listOf(URI("https://example.test/path?x=1&y=2")), opened)
    }

    @Test
    fun readsMostRecentlyUsedChromeProfileForToolAndIndex() {
        val root = Files.createDirectories(temp.resolve("Google/Chrome/User Data"))
        val profile = Files.createDirectory(root.resolve("Profile 4"))
        Files.writeString(root.resolve("Local State"), """{"profile":{"last_used":"Profile 4"}}""")
        DriverManager.getConnection("jdbc:sqlite:${profile.resolve("History")}").use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE urls (last_visit_time INTEGER, url TEXT, title TEXT)")
                it.execute(
                    """INSERT INTO urls VALUES
                    (13300000000000001, 'https://example.test/old', 'Older'),
                    (13300000000000002, 'https://example.test/new', 'Newest'),
                    (13300000000000003, 'file:///C:/test', 'Local file')
                    """.trimIndent(),
                )
            }
        }

        val profiles = WindowsChromiumProfiles(temp)
        val tool = ToolWindowsBrowserInfo(BrowserType.CHROME, profiles)
        assertEquals("ChromeInfo", tool.name)
        val result = tool.invoke(ToolWindowsBrowserInfo.Input(ToolWindowsBrowserInfo.InfoType.history, count = 1), meta)
        assertTrue(result.endsWith("|https://example.test/new|Newest"))
        assertEquals(1, result.lines().size)
        val index = DesktopDataExtractor(mockk(), mockk()) { count -> profiles.history(BrowserType.CHROME, count) }.browserHistory()
        assertEquals(
            listOf("Newest, https://example.test/new", "Older, https://example.test/old"),
            index.map { it.text.substringBeforeLast(", ") },
        )
        assertTrue(index.all { it.type == StorredType.BROWSER_HISTORY })
    }

    @Test
    fun reportsLockedHistoryWithoutExposingTheProfilePath() {
        val profile = Files.createDirectories(temp.resolve("Microsoft/Edge/User Data/Default"))
        val tool = ToolWindowsBrowserInfo(BrowserType.EDGE, WindowsChromiumProfiles(temp))
        DriverManager.getConnection("jdbc:sqlite:${profile.resolve("History")}").use { connection ->
            connection.createStatement().use {
                it.execute("BEGIN EXCLUSIVE")
                val error = assertFailsWith<BadInputException> {
                    tool.invoke(ToolWindowsBrowserInfo.Input(ToolWindowsBrowserInfo.InfoType.history), meta)
                }
                assertTrue("Microsoft Edge" in error.message.orEmpty() && temp.toString() !in error.message.orEmpty())
            }
        }
    }

    @Test
    fun readsNestedEdgeBookmarksAndIgnoresInvalidProfileNames() {
        val profile = Files.createDirectories(temp.resolve("Microsoft/Edge/User Data/Default"))
        Files.writeString(profile.parent.resolve("Local State"), """{"profile":{"last_used":"../Outside"}}""")
        Files.writeString(profile.resolve("Bookmarks"),
            """{"roots":{"bookmark_bar":{"children":[
                {"type":"url","name":"Script","url":"javascript:void(0)"},
                {"type":"folder","children":[{"type":"url","name":"Nested","url":"https://example.test/nested"}]}
            ]}}}""",
        )
        val tool = ToolWindowsBrowserInfo(BrowserType.EDGE, WindowsChromiumProfiles(temp))
        assertEquals("EdgeInfo", tool.name)
        assertEquals(
            """[{"name":"Nested","url":"https://example.test/nested"}]""",
            tool.invoke(ToolWindowsBrowserInfo.Input(ToolWindowsBrowserInfo.InfoType.bookmarks), meta),
        )
    }

    @Test
    fun usesWindowsModifiersForBrowserShortcuts() {
        assertEquals(listOf(WinUser.VK_CONTROL, KeyEvent.VK_T), windowsBrowserKeys(HotKey.new_tab))
        assertEquals(listOf(WinUser.VK_CONTROL, WinUser.VK_SHIFT, KeyEvent.VK_T), windowsBrowserKeys(HotKey.open_just_closed_tab))
        assertEquals(listOf(KeyEvent.VK_F11), windowsBrowserKeys(HotKey.full_screen_toggle))
    }
}
