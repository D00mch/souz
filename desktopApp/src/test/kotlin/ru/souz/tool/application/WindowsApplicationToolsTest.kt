package ru.souz.tool.application

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.restJsonMapper
import ru.souz.runtime.files.FilesToolUtil
import ru.souz.runtime.sandbox.SandboxPathInfo
import ru.souz.tool.BadInputException
import ru.souz.tool.ToolRunBashCommand
import java.net.URI
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WindowsApplicationToolsTest {
    @TempDir
    lateinit var temp: Path
    private val files = mockk<FilesToolUtil>()
    private val apps = mockk<WindowsApplications>()
    private val meta = ToolInvocationMeta.localDefault()
    private val open = ToolOpen(mockk<ToolRunBashCommand>(), files, apps)

    @Test
    fun `opens installed names and web URLs through the Windows adapter`() {
        val url = URI("https://example.test/a")
        every { apps.launchInstalled("Notepad") } returns true
        every { apps.openUrl(url) } returns Unit

        assertEquals("Done", open.invoke(ToolOpen.Input("Notepad"), meta))
        assertEquals("Done", open.invoke(ToolOpen.Input(url.toString()), meta))
        verify(exactly = 1) { apps.launchInstalled("Notepad") }
        verify(exactly = 1) { apps.openUrl(url) }
        verify(exactly = 0) { files.resolvePath(any(), any()) }
    }

    @Test
    fun `opens documents but rejects loose executables scripts and shortcuts`() {
        every { apps.launchInstalled(any()) } returns false
        every { apps.openPath(temp.resolve("My notes.txt")) } returns Unit

        fun openFile(name: String): String {
            val path = temp.resolve(name)
            val file = SandboxPathInfo(
                path.toString(), path.toString(), name, temp.toString(),
                exists = true, isDirectory = false, isRegularFile = true, isSymbolicLink = false,
            )
            every { files.resolvePath(path.toString(), meta) } returns file
            every { files.localPathOrNull(file, meta) } returns path
            return open.invoke(ToolOpen.Input(path.toString()), meta)
        }

        assertEquals("Done", openFile("My notes.txt"))
        for (extension in listOf("exe", "lnk", "Py", "pyw", "sh", "jar", "appref-ms", "msix")) {
            assertFailsWith<BadInputException>(extension) { openFile("example.$extension") }
        }
        verify(exactly = 1) { apps.openPath(temp.resolve("My notes.txt")) }
    }

    @Test
    fun `opens the best matching folder without reading other paths`() {
        val home = mockk<SandboxPathInfo>()
        val missing = mockk<SandboxPathInfo> { every { exists } returns false }
        val best = temp.resolve("Downloads")
        val other = temp.resolve("Documents/Downloads archive")
        val chosen = directory(best)
        every { apps.launchInstalled("Downloads") } returns false
        every { files.resolvePath("Downloads", meta) } returns missing
        every { files.resolveSafeExistingDirectory("~", meta) } returns home
        every { files.listDescendants(home, Int.MAX_VALUE, false, meta) } returns listOf(directory(other), chosen)
        every { files.resolveSafeExistingDirectory(best.toString(), meta) } returns chosen
        every { files.localPathOrNull(chosen, meta) } returns best
        every { apps.openPath(best) } returns Unit

        assertEquals("Opened $best. Other matching folders are available.", open.invoke(ToolOpen.Input("Downloads"), meta))
        verify(exactly = 1) { apps.openPath(best) }
        verify(exactly = 0) { apps.openPath(other) }
    }

    @Test
    fun `publishes Windows app ids and running pids in the existing tool schema`() {
        every { apps.installed() } returns listOf(WindowsApp("Package!App", "Fixture"))
        every { apps.running() } returns listOf(WindowsApp("fixture.exe", "Fixture", 42L))
        val tool = ToolShowApps(files, mockk<ToolRunBashCommand>(), apps)

        val installed = restJsonMapper.readTree(tool.invoke(ToolShowApps.Input(ToolShowApps.AppState.installed), meta)).single()
        assertEquals("Package!App", installed["app-bundle-id"].asText())
        assertEquals("Fixture", installed["app-name"].asText())
        assertTrue(!installed.has("app-pid"))

        val running = restJsonMapper.readTree(tool.invoke(ToolShowApps.Input(ToolShowApps.AppState.running), meta)).single()
        assertEquals("fixture.exe", running["app-bundle-id"].asText())
        assertEquals(42L, running["app-pid"].asLong())
    }

    @Test
    fun `native AppsFolder and top-level process lookups return consistent Windows entries`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val actual = WindowsApplications()
        val installed = actual.installed()
        assertTrue(installed.isNotEmpty())
        assertTrue(installed.all { it.id.isNotBlank() && it.name.isNotBlank() && it.pid == null })
        assertEquals(installed.size, installed.map { it.id.lowercase() }.toSet().size)

        val running = actual.running()
        assertTrue(running.all { (it.pid ?: 0) > 0 && it.id.isNotBlank() })
        assertEquals(running.size, running.map { it.pid }.toSet().size)
    }

    private fun directory(path: Path): SandboxPathInfo = mockk {
        every { this@mockk.path } returns path.toString()
        every { name } returns path.fileName.toString()
        every { isDirectory } returns true
    }
}
