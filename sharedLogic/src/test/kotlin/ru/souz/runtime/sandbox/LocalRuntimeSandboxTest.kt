package ru.souz.runtime.sandbox

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import ru.souz.db.SettingsProvider
import ru.souz.db.SettingsProviderImpl
import ru.souz.runtime.sandbox.local.LocalRuntimeSandbox
import ru.souz.test.createDirectoryLink
import ru.souz.test.createSymbolicLinkOrSkip
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalRuntimeSandboxTest {
    private val createdPaths = mutableListOf<Path>()

    @AfterTest
    fun cleanup() {
        createdPaths.asReversed().forEach { path ->
            runCatching { path.toFile().deleteRecursively() }
        }
        createdPaths.clear()
    }

    @Test
    fun `resolves tilde and relative paths inside sandbox home`() {
        val home = createTempDirectory("sandbox-home-")
        val stateRoot = createTempDirectory("sandbox-state-")
        val sandbox = createSandbox(home = home, stateRoot = stateRoot)

        val tildePath = sandbox.fileSystem.resolvePath("~/notes.txt")
        val relativePath = sandbox.fileSystem.resolvePath("drafts/today.md")

        assertTrue(Path.of(tildePath.sandboxPath).endsWith("notes.txt"))
        assertTrue(Path.of(relativePath.sandboxPath).endsWith(Path.of("drafts/today.md")))
        assertEquals(home.toString(), sandbox.runtimePaths.homePath)
        assertEquals(stateRoot.resolve("skills").toString(), sandbox.runtimePaths.skillsDirPath)
    }

    @Test
    fun `marks forbidden and default app data descendants as unsafe after sandbox path expansion`() {
        val home = createTempDirectory("sandbox-home-")
        val stateRoot = createTempDirectory("sandbox-state-")
        val forbiddenRoot = home.resolve("Private").createDirectories()
        val safeFile = home.resolve("workspace/notes.txt").apply {
            parent.createDirectories()
            writeText("ok")
        }
        val forbiddenFile = forbiddenRoot.resolve("secret.txt").apply {
            parent.createDirectories()
            writeText("nope")
        }
        val appDataFolder = if (System.getProperty("os.name").startsWith("Windows")) "AppData" else "Library"
        val appDataFile = home.resolve(appDataFolder).resolve("Browser/Login Data").apply {
            parent.createDirectories()
            writeText("nope")
        }
        val sandbox = createSandbox(
            home = home,
            stateRoot = stateRoot,
            forbiddenFolders = SettingsProviderImpl.DEFAULT_FORBIDDEN_FOLDERS + forbiddenRoot.toString(),
        )

        val safePath = sandbox.fileSystem.resolvePath(safeFile.toString())
        val blockedPath = sandbox.fileSystem.resolvePath(forbiddenFile.toString())
        val appDataPath = sandbox.fileSystem.resolvePath(appDataFile.toString())

        assertTrue(sandbox.fileSystem.isPathSafe(safePath))
        assertFalse(sandbox.fileSystem.isPathSafe(blockedPath))
        assertFalse(sandbox.fileSystem.isPathSafe(appDataPath))
    }

    @Test
    fun `new file under symlink parent cannot escape home`() {
        val home = createTempDirectory("sandbox-home-")
        val outside = createTempDirectory("sandbox-outside-")
        val stateRoot = createTempDirectory("sandbox-state-")

        val link = createSymbolicLinkOrSkip(home.resolve("escape"), outside)

        assertTrue(Files.isSymbolicLink(link), "Test setup failed: link is not a symlink")

        val sandbox = createSandbox(home = home, stateRoot = stateRoot)
        val target = sandbox.fileSystem.resolvePath("~/escape/new.txt")

        assertFalse(sandbox.fileSystem.isPathSafe(target))
        assertThrows<Exception> {
            sandbox.fileSystem.writeText(target, "should not escape")
        }

        assertFalse(Files.exists(outside.resolve("new.txt")))
    }

    @Test
    fun `list descendants excludes symlink files that resolve outside sandbox`() {
        val home = createTempDirectory("home-")
        val outside = createTempDirectory("outside-")
        val safeFile = home.resolve("notes.txt").apply { writeText("safe") }
        val outsideFile = outside.resolve("secret.txt").apply { writeText("secret") }
        createSymbolicLinkOrSkip(home.resolve("escape.txt"), outsideFile)
        val sandbox = createSandbox(home, stateRoot = createTempDirectory("state-"))

        val descendants = sandbox.fileSystem.listDescendants(
            root = sandbox.fileSystem.resolveExistingDirectory(home.toString()),
        )

        assertTrue(descendants.any { it.path == safeFile.toRealPath().toString() })
        assertFalse(descendants.any { it.rawPath == home.resolve("escape.txt").toString() })
        assertFalse(descendants.any { it.path == outsideFile.toRealPath().toString() })
    }

    @Test
    fun `list descendants follows directory links inside sandbox once and skips those outside`() {
        val home = createTempDirectory("home-").toRealPath()
        val outside = createTempDirectory("outside-")
        val inside = home.resolve("inside").createDirectories()
        inside.resolve("a.txt").writeText("a")
        outside.resolve("secret.txt").writeText("secret")
        val links = listOf(
            createDirectoryLink(home.resolve("inside-link"), inside),
            createDirectoryLink(home.resolve("outside-link"), outside),
            createDirectoryLink(inside.resolve("loop-link"), inside),
        )
        val sandbox = createSandbox(home, stateRoot = createTempDirectory("state-"))

        try {
            val descendants = sandbox.fileSystem.listDescendants(
                root = sandbox.fileSystem.resolveExistingDirectory(home.toString()),
            )

            assertEquals(
                listOf(
                    home.resolve("inside").toString() to inside.toString(),
                    home.resolve("inside-link").toString() to inside.toString(),
                    home.resolve("inside-link/a.txt").toString() to inside.resolve("a.txt").toString(),
                    home.resolve("inside-link/loop-link").toString() to inside.toString(),
                    home.resolve("inside/a.txt").toString() to inside.resolve("a.txt").toString(),
                    home.resolve("inside/loop-link").toString() to inside.toString(),
                ),
                descendants.map { it.rawPath to it.path }.sortedBy { it.first },
            )
        } finally {
            // The cleanup follows directory links, so remove the links themselves first.
            links.forEach(Files::delete)
        }
    }

    @Test
    fun `delete recursively removes sandbox directory tree`() {
        val home = createTempDirectory("sandbox-home-")
        val stateRoot = createTempDirectory("sandbox-state-")
        val sandbox = createSandbox(home = home, stateRoot = stateRoot)
        val root = home.resolve("skills/tmp").apply { createDirectories() }
        root.resolve("nested").createDirectories()
        root.resolve("nested/SKILL.md").writeText("skill")

        val path = sandbox.fileSystem.resolveExistingDirectory(root.toString())
        sandbox.fileSystem.delete(path, recursively = true)

        assertFalse(Files.exists(root))
    }

    private fun createSandbox(
        home: Path,
        stateRoot: Path,
        forbiddenFolders: List<String> = emptyList(),
    ): LocalRuntimeSandbox {
        val settingsProvider = mockk<SettingsProvider>()
        every { settingsProvider.forbiddenFolders } returns forbiddenFolders
        return LocalRuntimeSandbox(
            scope = SandboxScope(userId = "user-1"),
            settingsProvider = settingsProvider,
            homePath = home,
            stateRoot = stateRoot,
        )
    }

    private fun createTempDirectory(prefix: String): Path =
        Files.createTempDirectory(prefix).also(createdPaths::add)
}
