package tool.files

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import ru.souz.db.SettingsProvider
import ru.souz.llms.ToolInvocationMeta
import ru.souz.runtime.sandbox.RuntimeSandboxFactory
import ru.souz.runtime.sandbox.SandboxScope
import ru.souz.runtime.sandbox.local.LocalRuntimeSandbox
import ru.souz.test.invoke
import ru.souz.test.suspendInvoke
import ru.souz.tool.BadInputException
import ru.souz.tool.ImmediateToolPermissionBroker
import ru.souz.tool.ToolPermissionBroker
import ru.souz.tool.files.DeferredToolModifyPermissionBroker
import ru.souz.runtime.files.FilesToolUtil
import ru.souz.tool.files.ToolDeleteFile
import ru.souz.tool.files.ToolExtractText
import ru.souz.tool.files.ToolFindInFiles
import ru.souz.tool.files.ToolFindTextInFiles
import ru.souz.tool.files.ToolListFiles
import ru.souz.tool.files.ToolModifyApplyStatus
import ru.souz.tool.files.ToolModifyFile
import ru.souz.tool.files.ToolModifySelectionAction
import ru.souz.tool.files.ToolMoveFile
import ru.souz.tool.files.ToolNewFile
import ru.souz.tool.files.ToolReadPdfPages
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ToolTest {
    companion object {
        private const val PDF_FIXTURE_NAME = "Android_ исследование IPC Android и хукинг нативных библиотек — «Хакер».pdf"
    }

    private val filesToolUtil: FilesToolUtil = mockk()
    private val createdTempDirs = mutableListOf<File>()

    @AfterTest
    fun cleanupTempDirectories() {
        createdTempDirs.asReversed().forEach { it.deleteRecursively() }
        createdTempDirs.clear()
    }

    private fun createTempDirectory(prefix: String = "souz-test-"): File =
        Files.createTempDirectory(fixtureDirectory().toPath(), prefix)
            .toFile()
            .also(createdTempDirs::add)

    private fun fixtureRoot(): File {
        val starts = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        for (base in starts) {
            val candidates = listOf(
                File(base, "sharedLogic/src/test/resources"),
                File(base, "src/test/resources"),
            )
            val found = candidates.firstOrNull { it.exists() }
            if (found != null) return found
        }
        error("Fixture resources directory not found")
    }

    private fun fixtureDirectory(): File = File(fixtureRoot(), "directory")

    private fun copyFixtureToTempDirectory(name: String): File {
        val stream = sequenceOf(name, "directory/$name")
            .mapNotNull { path -> javaClass.classLoader.getResourceAsStream(path) }
            .firstOrNull()
            ?: run {
                val source = listOf(
                    File(fixtureRoot(), name),
                    File(fixtureDirectory(), name),
                ).firstOrNull { it.exists() }
                if (source != null) {
                    val dir = createTempDirectory()
                    val target = File(dir, name)
                    source.copyTo(target, overwrite = true)
                    return target
                }
                error("Fixture $name not found")
            }

        val dir = createTempDirectory()
        val target = File(dir, name)
        stream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        return target
    }

    private fun copyPdfFixtureToTempDirectory(): File = copyFixtureToTempDirectory(PDF_FIXTURE_NAME)

    private fun createSampleFiles(baseDir: File) {
        val nestedDir = File(baseDir, "directory").apply { mkdirs() }
        File(nestedDir, "file.txt").writeText("Nested")
        File(baseDir, "sample.csv").writeText("name,score\nAlice,1")
        File(baseDir, "test.txt").writeText("Test content\n")
    }

    private fun createFilesToolUtil(
        forbiddenFolders: List<String>,
        homeDir: File = fixtureRoot(),
    ): FilesToolUtil {
        val settingsProvider = mockk<SettingsProvider>()
        every { settingsProvider.forbiddenFolders } returns forbiddenFolders
        return FilesToolUtil(
            LocalRuntimeSandbox(
                scope = SandboxScope(userId = "tool-test-user"),
                settingsProvider = settingsProvider,
                homePath = homeDir.canonicalFile.toPath(),
                stateRoot = createTempDirectory(prefix = "souz-test-state-").toPath(),
            )
        )
    }

    @Test
    fun `test isPathSafe allows non-forbidden paths`() {
        val tempDir = createTempDirectory()
        val forbiddenDir = createTempDirectory()
        val filesToolUtil = createFilesToolUtil(listOf(forbiddenDir.absolutePath, "~/Library/"))
        try {
            val safeFile = File(tempDir, "safe.txt").apply { writeText("ok") }
            assertEquals(true, filesToolUtil.isPathSafe(safeFile))
        } finally {
            tempDir.deleteRecursively()
            forbiddenDir.deleteRecursively()
        }
    }

    @Test
    fun `test isPathSafe blocks forbidden paths and canonical traversal`() {
        val forbiddenDir = createTempDirectory()
        val filesToolUtil = createFilesToolUtil(listOf(forbiddenDir.absolutePath, "~/Library/"))
        try {
            val directForbidden = File(forbiddenDir, "blocked.txt").apply { writeText("nope") }
            assertEquals(false, filesToolUtil.isPathSafe(directForbidden))

            val traversalPath = File(forbiddenDir.parentFile, "${forbiddenDir.name}/blocked.txt")
            assertEquals(false, filesToolUtil.isPathSafe(traversalPath))
        } finally {
            forbiddenDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolReadPdfPages reads fixture pdf`() {
        val filesToolUtil = createFilesToolUtil(forbiddenFolders = listOf("~/Library/"))
        val fixturePdf = copyPdfFixtureToTempDirectory()

        val result = ToolReadPdfPages(filesToolUtil)
            .invoke(ToolReadPdfPages.Input(filePath = fixturePdf.absolutePath, startPage = 1))

        assertFalse(result.startsWith("Error:"))
        assertFalse(result.startsWith("IO Error"))
        assertFalse(result.startsWith("Unexpected error"))
        assertTrue(result.contains("=== PDF CONTENT (Pages 1-1 of"))

        fixturePdf.parentFile?.deleteRecursively()
    }

    @Test
    fun `test ToolReadPdfPages validates non-pdf and missing files`() {
        val filesToolUtil = createFilesToolUtil(forbiddenFolders = listOf("~/Library/"))
        val tool = ToolReadPdfPages(filesToolUtil)
        val nonPdfFile = copyFixtureToTempDirectory("file.txt")

        val nonPdfResult = tool.invoke(ToolReadPdfPages.Input(filePath = nonPdfFile.absolutePath))
        assertEquals("Error: Expecting .pdf file", nonPdfResult)

        val missingPath = File(nonPdfFile.parentFile, "missing.pdf").absolutePath
        val missingResult = tool.invoke(ToolReadPdfPages.Input(filePath = missingPath))
        assertEquals("Error: File not found at $missingPath", missingResult)

        nonPdfFile.parentFile?.deleteRecursively()
    }

    @Test
    fun `test ToolReadPdfPages reports out-of-range page`() {
        val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
        val fixturePdf = copyPdfFixtureToTempDirectory()

        val result = ToolReadPdfPages(filesToolUtil)
            .invoke(ToolReadPdfPages.Input(filePath = fixturePdf.absolutePath, startPage = 10000))

        assertContains(result, "Error: Requested page 10000 but document only has")

        fixturePdf.parentFile?.deleteRecursively()
    }

    @Test
    fun `test ToolExtractText supports plain text previews for multiple extensions`() {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(forbiddenFolders = listOf("~/Library/"))
            val tool = ToolExtractText(filesToolUtil)
            val fixtureText = copyFixtureToTempDirectory("file.txt")

            val markdownFile = File(tempDir, "notes.md").apply {
                writeText("# Notes\n\n- Alpha\n- Beta\n")
            }
            val jsonFile = File(tempDir, "payload.json").apply {
                writeText("""{"name":"Souz","enabled":true}""")
            }
            val yamlFile = File(tempDir, "config.yaml").apply {
                writeText("name: Souz\nenabled: true\n")
            }

            val cases = listOf(
                fixtureText.path to "Содержимое file.txt",
                markdownFile.path to "# Notes",
                jsonFile.path to "\"name\":\"Souz\"",
                yamlFile.path to "enabled: true"
            )

            cases.forEach { (path, expectedText) ->
                val extracted = tool.invoke(ToolExtractText.Input(path))
                assertContains(extracted, "=== METADATA ===")
                assertContains(extracted, "Filename: ${File(path).name}")
                assertContains(extracted, "Content-Type: text/plain (direct)")
                assertContains(extracted, "Charset: UTF-8")
                assertContains(extracted, "=== CONTENT ===")
                assertContains(extracted, expectedText)
            }
            fixtureText.parentFile?.deleteRecursively()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolExtractText reads provided xlsx fixtures`() {
        val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
        val tool = ToolExtractText(filesToolUtil)
        val expectedMarkersByFile = mapOf(
            "clients.xlsx" to "Client A",
            "orders.xlsx" to "OrderID",
            "price.xlsx" to "Laptop",
            "sales.xlsx" to "Ivanov"
        )

        expectedMarkersByFile.forEach { (fileName, expectedMarker) ->
            val fixture = copyFixtureToTempDirectory(fileName)
            val extracted = tool.invoke(ToolExtractText.Input(fixture.absolutePath))
            assertContains(extracted, "=== METADATA ===")
            assertContains(extracted, "Filename: $fileName")
            assertContains(extracted, "=== CONTENT ===")
            assertContains(extracted, expectedMarker)
            fixture.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `test ToolListFiles`() {
        val tempDir = createTempDirectory()
        val canonicalBase = tempDir.canonicalPath
        try {
            createSampleFiles(tempDir)
            val listFiles = ToolListFiles(createFilesToolUtil(listOf("~/Library/")))
            val resources = listFiles(ToolListFiles.Input(tempDir.absolutePath))
            val resourceFiles = resources.removePrefix("[").removeSuffix("]").split(",").toSet()
            assertEquals(
                setOf(
                    "$canonicalBase/directory/",
                    "$canonicalBase/directory/file.txt",
                    "$canonicalBase/sample.csv",
                    "$canonicalBase/test.txt",
                ),
                resourceFiles
            )
            assertEquals(resources, listFiles(ToolListFiles.Input(tempDir.absolutePath, depth = 0)))
            assertEquals(resources, listFiles(ToolListFiles.Input(tempDir.absolutePath, depth = -1)))
            val l = LoggerFactory.getLogger(ToolTest::class.java)
            l.info(resources)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    @Ignore
    fun `test ToolFindInFiles`() {
        val resources = ToolFindInFiles(filesToolUtil)
            .invoke(ToolFindInFiles.Input(fixtureRoot().path, "Alice"))
        println(resources)
        assertContains(resources, "sample.csv")
    }

    @Test
    fun `test ToolNewFile, ToolModifyFile, ToolMoveFile, ToolDeleteFile lifecycle`() {
        val content = "Test\n"
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"), homeDir = tempDir)
            val resources = tempDir.absolutePath
            val newFileName = "${UUID.randomUUID()}.txt"
            val path = "$resources/$newFileName"
            val movedPath = "$resources/moved-$newFileName"

            // create new file
            ToolNewFile(filesToolUtil).invoke(ToolNewFile.Input(path, text = content))
            assertEquals(content, File(path).readText())

            // modify new
            val newContent = "New\n"
            ToolModifyFile(filesToolUtil).invoke(
                ToolModifyFile.Input(
                    path = path,
                    oldString = content.trimEnd('\n'),
                    newString = newContent.trimEnd('\n'),
                )
            )

            // move
            ToolMoveFile(filesToolUtil).invoke(ToolMoveFile.Input(path, movedPath))
            assertEquals(newContent, File(movedPath).readText())

            // find
            val findResult = ToolFindTextInFiles(filesToolUtil)
                .invoke(ToolFindTextInFiles.Input(path = resources, "New"))
            assertEquals("[moved-$newFileName]", findResult)

            // delete
            ToolDeleteFile(filesToolUtil).invoke(ToolDeleteFile.Input(movedPath))
            assertFalse(File(movedPath).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile edits file with spaces in the name and preserves line endings`() {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val fileName = "my note.txt"
            val path = "${tempDir.absolutePath}/$fileName"
            File(path).writeText("Hello\r\n")

            val result = ToolModifyFile(filesToolUtil).invoke(
                ToolModifyFile.Input(
                    path = path,
                    oldString = "Hello\n",
                    newString = "Hello\nWorld\n",
                )
            )

            assertEquals("OK", result)
            assertEquals("Hello\r\nWorld\r\n", File(path).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile preserves mixed line endings outside replaced region`() {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/mixed-eol.txt"
            File(path).writeText("first\r\nsecond\nthird\r\n")

            val result = ToolModifyFile(filesToolUtil).invoke(
                ToolModifyFile.Input(
                    path = path,
                    oldString = "second\n",
                    newString = "SECOND\n",
                )
            )

            assertEquals("OK", result)
            assertEquals("first\r\nSECOND\nthird\r\n", File(path).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test readEditableUtf8TextFile exposes raw offsets for mixed line endings`() {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/mixed-eol-index.txt"
            File(path).writeText("first\r\nsecond\nthird\r\n")

            val editable = filesToolUtil.readEditableUtf8TextFile(filesToolUtil.resolveSafeExistingFile(path))
            val match = "second\n"
            val normalizedStart = editable.normalizedText.indexOf(match)
            val normalizedEnd = normalizedStart + match.length

            assertEquals("first\nsecond\nthird\n", editable.normalizedText)
            assertEquals(
                expected = match,
                actual = editable.rawText.substring(
                    editable.normalizedTextIndex.rawOffsets[normalizedStart],
                    editable.normalizedTextIndex.rawOffsets[normalizedEnd],
                ),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile replaceAll updates all matches`() {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/replace-all.txt"
            File(path).writeText("foo=1\nfoo=1\n")

            val result = ToolModifyFile(filesToolUtil).invoke(
                ToolModifyFile.Input(
                    path = path,
                    oldString = "foo=1",
                    newString = "foo=2",
                    replaceAll = true,
                )
            )

            assertEquals("OK", result)
            assertEquals("foo=2\nfoo=2\n", File(path).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile rejects ambiguous match when replaceAll is false`() {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/ambiguous.txt"
            File(path).writeText("x\nx\n")

            val error = assertFailsWith<BadInputException> {
                ToolModifyFile(filesToolUtil).invoke(
                    ToolModifyFile.Input(
                        path = path,
                        oldString = "x",
                        newString = "y",
                    )
                )
            }

            assertContains(error.message.orEmpty(), "replaceAll is false")
            assertEquals("x\nx\n", File(path).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile rejects non text files`() {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/image.png"
            File(path).writeBytes(byteArrayOf(0x01, 0x02, 0x03))

            val error = assertFailsWith<BadInputException> {
                ToolModifyFile(filesToolUtil).invoke(
                    ToolModifyFile.Input(
                        path = path,
                        oldString = "a",
                        newString = "b",
                    )
                )
            }

            assertContains(error.message.orEmpty(), "Unsupported file type")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile validates input before asking permission`() = runTest {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/prevalidate.txt"
            File(path).writeText("line\n")

            val settingsProvider = mockk<SettingsProvider>()
            every { settingsProvider.safeModeEnabled } returns true
            val permissionBroker = DeferredToolModifyPermissionBroker(settingsProvider, filesToolUtil)
            val tool = ToolModifyFile(filesToolUtil, permissionBroker)

            val error = assertFailsWith<BadInputException> {
                tool.suspendInvoke(
                    ToolModifyFile.Input(
                        path = path,
                        oldString = "missing",
                        newString = "LINE",
                    )
                )
            }

            assertContains(error.message.orEmpty(), "not found")
            assertEquals(null, permissionBroker.snapshotPendingReview())
            assertEquals("line\n", File(path).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile stages generated patch preview for review`() = runTest {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/preview.txt"
            File(path).writeText("line\n")

            val settingsProvider = mockk<SettingsProvider>()
            every { settingsProvider.safeModeEnabled } returns true
            val permissionBroker = DeferredToolModifyPermissionBroker(settingsProvider, filesToolUtil)
            val tool = ToolModifyFile(filesToolUtil, permissionBroker)

            val result = tool.suspendInvoke(
                ToolModifyFile.Input(
                    path = path,
                    oldString = "line",
                    newString = "LINE",
                )
            )

            val review = permissionBroker.snapshotPendingReview()
            assertEquals("Staged, not yet applied", result)
            assertEquals(File(path).canonicalPath, review?.items?.singleOrNull()?.path)
            assertContains(review?.items?.singleOrNull()?.patchPreview.orEmpty(), "--- a/preview.txt")
            assertContains(review?.items?.singleOrNull()?.patchPreview.orEmpty(), "+++ b/preview.txt")
            assertContains(review?.items?.singleOrNull()?.patchPreview.orEmpty(), "+LINE")
            assertEquals("line\n", File(path).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `staged edits use the latest virtual text after a rejected edit and reset after apply`() = runTest {
        val path = File(createTempDirectory(), "sequential.txt").apply { writeText("original\n") }
        val settingsProvider = mockk<SettingsProvider>()
        every { settingsProvider.safeModeEnabled } returns true
        val broker = DeferredToolModifyPermissionBroker(settingsProvider, createFilesToolUtil(emptyList()))
        broker.stageEdit(ToolModifyFile.Input(path = path.path, oldString = "original", newString = "first"))
        val firstReview = broker.snapshotPendingReview() ?: error("Expected first edit")

        assertFailsWith<BadInputException> {
            broker.stageEdit(ToolModifyFile.Input(path = path.path, oldString = "missing", newString = "invalid"))
        }
        assertEquals(firstReview, broker.snapshotPendingReview())
        broker.stageEdit(ToolModifyFile.Input(path = path.path, oldString = "first", newString = "second"))
        val review = broker.snapshotPendingReview() ?: error("Expected sequential edits")
        assertEquals(1, firstReview.items.size)
        assertEquals(2, review.items.size)
        assertEquals("original\n", path.readText())

        val applied = broker.applySelection(review.items.map { it.id }.toSet(), ToolModifySelectionAction.APPLY_SELECTED)
        assertEquals(listOf(ToolModifyApplyStatus.APPLIED, ToolModifyApplyStatus.APPLIED), applied.items.map { it.status })
        assertEquals("second\n", path.readText())
        assertFalse(broker.hasPendingEdits())

        broker.stageEdit(ToolModifyFile.Input(path = path.path, oldString = "second", newString = "discarded"))
        broker.clearPending()
        assertFalse(broker.hasPendingEdits())
        assertEquals("second\n", path.readText())
    }

    @Test
    fun `test ToolModifyFile staged apply preserves mixed line endings outside replaced region`() = runTest {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/mixed-eol-staged.txt"
            File(path).writeText("first\r\nsecond\nthird\r\n")

            val settingsProvider = mockk<SettingsProvider>()
            every { settingsProvider.safeModeEnabled } returns true
            val permissionBroker = DeferredToolModifyPermissionBroker(settingsProvider, filesToolUtil)
            val tool = ToolModifyFile(filesToolUtil, permissionBroker)

            val stageResult = tool.suspendInvoke(
                ToolModifyFile.Input(
                    path = path,
                    oldString = "second\n",
                    newString = "SECOND\n",
                )
            )

            val stagedId = permissionBroker.snapshotPendingReview()?.items?.singleOrNull()?.id
                ?: error("Expected staged review item")
            val applyResult = permissionBroker.applySelection(
                selectedIds = setOf(stagedId),
                action = ToolModifySelectionAction.APPLY_SELECTED,
            )

            assertEquals("Staged, not yet applied", stageResult)
            assertEquals(ToolModifyApplyStatus.APPLIED, applyResult.items.single().status)
            assertEquals("first\r\nSECOND\nthird\r\n", File(path).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile staged review preserves invocation sandbox metadata`() = runTest {
        val defaultHome = createTempDirectory("souz-default-home-")
        val scopedHome = createTempDirectory("souz-scoped-home-")
        val defaultFile = File(defaultHome, "edit.txt").apply { writeText("default\n") }
        val scopedFile = File(scopedHome, "edit.txt").apply { writeText("scoped\n") }

        val settingsProvider = mockk<SettingsProvider>()
        every { settingsProvider.forbiddenFolders } returns emptyList()
        every { settingsProvider.safeModeEnabled } returns true
        val filesToolUtil = FilesToolUtil(
            RuntimeSandboxFactory { scope ->
                LocalRuntimeSandbox(
                    scope = scope,
                    settingsProvider = settingsProvider,
                    homePath = if (scope.userId == "scoped-user") {
                        scopedHome.toPath()
                    } else {
                        defaultHome.toPath()
                    },
                    stateRoot = createTempDirectory(prefix = "souz-scoped-state-").toPath(),
                )
            },
            scopeResolver = { meta -> SandboxScope(userId = meta.userId) },
        )
        val permissionBroker = DeferredToolModifyPermissionBroker(settingsProvider, filesToolUtil)
        val tool = ToolModifyFile(filesToolUtil, permissionBroker)
        val scopedMeta = ToolInvocationMeta(userId = "scoped-user", conversationId = "conversation-1")

        val result = tool.suspendInvoke(
            ToolModifyFile.Input(
                path = "~/edit.txt",
                oldString = "scoped",
                newString = "SCOPED",
            ),
            scopedMeta,
        )
        val stagedId = permissionBroker.snapshotPendingReview()?.items?.singleOrNull()?.id
            ?: error("Expected staged review item")
        val applyResult = permissionBroker.applySelection(
            selectedIds = setOf(stagedId),
            action = ToolModifySelectionAction.APPLY_SELECTED,
        )

        assertEquals("Staged, not yet applied", result)
        assertEquals(ToolModifyApplyStatus.APPLIED, applyResult.items.single().status)
        assertEquals("default\n", defaultFile.readText())
        assertEquals("SCOPED\n", scopedFile.readText())
    }

    @Test
    fun `test ToolModifyFile skips staged apply when file changes during review gap`() = runTest {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/stale.txt"
            File(path).writeText("line\n")

            val settingsProvider = mockk<SettingsProvider>()
            every { settingsProvider.safeModeEnabled } returns true
            val permissionBroker = DeferredToolModifyPermissionBroker(settingsProvider, filesToolUtil)
            val tool = ToolModifyFile(filesToolUtil, permissionBroker)

            tool.suspendInvoke(
                ToolModifyFile.Input(
                    path = path,
                    oldString = "line",
                    newString = "LINE",
                )
            )
            File(path).writeText("changed\n")

            val stagedId = permissionBroker.snapshotPendingReview()?.items?.singleOrNull()?.id
                ?: error("Expected staged review item")
            val applyResult = permissionBroker.applySelection(
                selectedIds = setOf(stagedId),
                action = ToolModifySelectionAction.APPLY_SELECTED,
            )

            assertEquals(ToolModifyApplyStatus.SKIPPED_EXTERNAL_CONFLICT, applyResult.items.single().status)
            assertEquals("changed\n", File(path).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolModifyFile applySelection marks deleted file as external conflict and continues`() = runTest {
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val deletedPath = "${tempDir.absolutePath}/deleted.txt"
            val appliedPath = "${tempDir.absolutePath}/applied.txt"
            File(deletedPath).writeText("alpha\n")
            File(appliedPath).writeText("beta\n")

            val settingsProvider = mockk<SettingsProvider>()
            every { settingsProvider.safeModeEnabled } returns true
            val permissionBroker = DeferredToolModifyPermissionBroker(settingsProvider, filesToolUtil)
            val tool = ToolModifyFile(filesToolUtil, permissionBroker)

            tool.suspendInvoke(
                ToolModifyFile.Input(
                    path = deletedPath,
                    oldString = "alpha",
                    newString = "ALPHA",
                )
            )
            tool.suspendInvoke(
                ToolModifyFile.Input(
                    path = appliedPath,
                    oldString = "beta",
                    newString = "BETA",
                )
            )

            assertTrue(File(deletedPath).delete())
            val pending = permissionBroker.snapshotPendingReview() ?: error("Expected staged review items")
            val applyResult = permissionBroker.applySelection(
                selectedIds = pending.items.mapTo(linkedSetOf()) { it.id },
                action = ToolModifySelectionAction.APPLY_SELECTED,
            )

            val deletedResult = applyResult.items.first { it.path == File(deletedPath).canonicalPath }
            val appliedResult = applyResult.items.first { it.path == File(appliedPath).canonicalPath }
            assertEquals(ToolModifyApplyStatus.SKIPPED_EXTERNAL_CONFLICT, deletedResult.status)
            assertContains(deletedResult.warning.orEmpty(), "no longer readable")
            assertEquals(ToolModifyApplyStatus.APPLIED, appliedResult.status)
            assertFalse(File(deletedPath).exists())
            assertEquals("BETA\n", File(appliedPath).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun hasOpenGlRuntime(): Boolean {
        val mapped = System.mapLibraryName("GL")
        val candidates = listOf(
            File("/usr/lib/x86_64-linux-gnu/$mapped"),
            File("/lib/x86_64-linux-gnu/$mapped"),
            File("/usr/lib64/$mapped"),
            File("/usr/lib/$mapped"),
        )
        return candidates.any { it.exists() }
    }

    @Test
    fun `test ToolDeleteFile returns disapproved when user rejects action`() = runBlocking {
        if (!hasOpenGlRuntime()) return@runBlocking
        val tempDir = createTempDirectory()
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"))
            val path = "${tempDir.absolutePath}/to-delete.txt"
            File(path).writeText("test")

            val settingsProvider = mockk<SettingsProvider>()
            every { settingsProvider.safeModeEnabled } returns true
            val permissionBroker: ToolPermissionBroker = ImmediateToolPermissionBroker(settingsProvider)
            val tool = ToolDeleteFile(filesToolUtil, permissionBroker)

            val resultDeferred = async {
                tool.suspendInvoke(ToolDeleteFile.Input(path))
            }
            val request = permissionBroker.requests.first()
            permissionBroker.resolve(request.id, approved = false)

            val result = resultDeferred.await()

            assertEquals("User disapproved", result)
            assertEquals(true, File(path).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `test ToolDeleteFile deletes folder`() {
        val tempDir = createTempDirectory(prefix = "souz-test-delete-folder-")
        try {
            val filesToolUtil = createFilesToolUtil(listOf("~/Library/"), homeDir = tempDir)
            val folderToDelete = File(tempDir, "folder-to-delete").apply { mkdirs() }
            File(folderToDelete, "nested.txt").writeText("nested")

            val result = ToolDeleteFile(filesToolUtil).invoke(ToolDeleteFile.Input(folderToDelete.absolutePath))

            assertContains(result, "Path moved to Trash")
            assertEquals(false, folderToDelete.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
