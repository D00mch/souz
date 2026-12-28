package ru.souz.runtime.sandbox.local

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import org.junit.jupiter.api.io.TempDir

class WindowsPortableGitArchiveTest {
    @Test
    fun `reuses a complete bundle and repairs missing files before changing versions`(@TempDir temp: Path) {
        val archive = temp.resolve("git.zip")
        val cache = temp.resolve("cache")
        val entries = mapOf("usr/bin/bash.exe" to "bash", "ucrt64/bin/git.exe" to "git", "LICENSE.txt" to "license")
        writeArchive(archive, entries)

        val first = unpackWindowsPortableGit(archive, cache)
        assertEquals("bash", Files.readString(first.resolve("usr/bin/bash.exe")))
        assertEquals(first, unpackWindowsPortableGit(archive, cache))

        Files.delete(first.resolve("usr/bin/bash.exe"))
        assertEquals(first, unpackWindowsPortableGit(archive, cache))
        assertEquals("bash", Files.readString(first.resolve("usr/bin/bash.exe")))

        writeArchive(archive, entries + ("usr/bin/bash.exe" to "updated"))
        val updated = unpackWindowsPortableGit(archive, cache)
        assertNotEquals(first, updated)
        assertEquals("updated", Files.readString(updated.resolve("usr/bin/bash.exe")))
        assertEquals("bash", Files.readString(first.resolve("usr/bin/bash.exe")))
    }

    @Test
    fun `rejects an entry leaving the temporary directory and removes the partial extraction`(@TempDir temp: Path) {
        val archive = temp.resolve("git.zip")
        val cache = temp.resolve("cache")
        for (entry in listOf("../../unwanted", "..\\..\\unwanted")) {
            writeArchive(archive, mapOf("usr/bin/bash.exe" to "bash", entry to "outside"))
            assertFailsWith<IllegalArgumentException> { unpackWindowsPortableGit(archive, cache) }
            assertFalse(Files.exists(cache.resolve("unwanted")))
            Files.list(cache).use { assertFalse(it.findAny().isPresent) }
        }
    }

    private fun writeArchive(path: Path, files: Map<String, String>) {
        ZipOutputStream(Files.newOutputStream(path)).use { output ->
            for ((name, content) in files) {
                output.putNextEntry(ZipEntry(name))
                output.write(content.encodeToByteArray())
                output.closeEntry()
            }
        }
    }
}
