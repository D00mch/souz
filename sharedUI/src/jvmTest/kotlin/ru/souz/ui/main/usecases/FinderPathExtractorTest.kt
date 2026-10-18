package ru.souz.ui.main.usecases

import io.mockk.every
import io.mockk.mockk
import ru.souz.runtime.files.FilesToolUtil
import ru.souz.ui.common.PathMetadataProvider
import java.nio.file.InvalidPathException
import kotlin.test.Test
import kotlin.test.assertEquals

class FinderPathExtractorTest {
    private val expectedPaths = listOf(
        "/Users/me/notes.txt",
        "C:/Users/me/Downloads",
        "D:/Work/Plans Q1",
        "C:/Users/me/report.pdf",
        "~/todo.md",
        "\$HOME/Draft notes.txt",
    )

    private val extractor = FinderPathExtractor(
        filesToolUtil = mockk<FilesToolUtil> {
            every { applyDefaultEnvs(any<String>()) } answers { firstArg() }
            every { applyDefaultEnvs("C:/bad|path") } throws InvalidPathException("C:/bad|path", "Invalid character")
        },
        pathMetadataProvider = object : PathMetadataProvider {
            override fun normalizePath(rawPath: String): String = rawPath.trim().replace('\\', '/')
            override fun displayName(rawPath: String): String = normalizePath(rawPath).substringAfterLast('/')
            override fun isDirectory(rawPath: String): Boolean = false
            override fun exists(rawPath: String): Boolean = normalizePath(rawPath) in expectedPaths
        },
    )

    @Test
    fun `extracts POSIX and Windows paths from every supported form`() {
        val content = """
            Ignore "C:/bad|path".
            Notes are in "/Users/me/notes.txt".
            See [downloads](C:/Users/me/Downloads)
            Folder: `D:\Work\Plans Q1`
            Saved to C:\Users\me\report.pdf.
            Todo: ~\todo.md
            Draft: ${'$'}HOME/Draft notes.txt
        """.trimIndent()

        assertEquals(expectedPaths, extractor.extract(content).map { it.path })
    }
}
