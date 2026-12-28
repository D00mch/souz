package ru.souz.runtime.sandbox.local

import ru.souz.llms.local.LocalModelStore
import ru.souz.paths.DefaultSouzPaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.zip.ZipFile

private const val DIRECTORY_PROPERTY = "souz.windowsPortableGit"
private const val ARCHIVE_PROPERTY = "souz.windowsPortableGitArchive"

internal val packagedWindowsGit: Path? by lazy {
    val archive = System.getProperty(ARCHIVE_PROPERTY)
    if (archive != null) {
        val cache = DefaultSouzPaths().stateRoot.resolve("native/portable-git")
        unpackWindowsPortableGit(Path.of(archive), cache)
    } else {
        System.getProperty(DIRECTORY_PROPERTY)?.let(Path::of)?.takeIf(::isGitDistribution)
    }
}

internal fun unpackWindowsPortableGit(archive: Path, cache: Path): Path {
    val target = cache.resolve(LocalModelStore.sha256(Files.newInputStream(archive)))
    if (isGitDistribution(target)) return target
    Files.createDirectories(cache)

    val work = Files.createTempDirectory(cache, ".unpack-")
    try {
        val staging = Files.createDirectory(work.resolve("git"))
        ZipFile(archive.toFile()).use { zip ->
            for (entry in zip.entries()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Portable Git extraction cancelled")
                val entryPath = staging.resolve(entry.name.replace('\\', '/')).normalize()
                require(entryPath.startsWith(staging) && entryPath != staging) { "Invalid Portable Git archive entry." }
                if (entry.isDirectory) {
                    Files.createDirectories(entryPath)
                } else {
                    Files.createDirectories(entryPath.parent)
                    zip.getInputStream(entry).use { Files.copy(it, entryPath) }
                }
            }
        }
        check(isGitDistribution(staging)) { "The packaged Portable Git archive is incomplete." }
        try {
            // Windows cannot replace a non-empty directory with an atomic move.
            if (Files.exists(target) && !isGitDistribution(target)) {
                Files.move(target, work.resolve("incomplete"), StandardCopyOption.ATOMIC_MOVE)
            }
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (error: IOException) {
            if (!isGitDistribution(target)) throw error
        }
        return target
    } finally {
        Files.walk(work).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}

private fun isGitDistribution(directory: Path): Boolean =
    Files.isRegularFile(directory.resolve("usr/bin/bash.exe")) &&
        Files.isRegularFile(directory.resolve("LICENSE.txt")) &&
        (Files.isRegularFile(directory.resolve("ucrt64/bin/git.exe")) ||
            Files.isRegularFile(directory.resolve("mingw64/bin/git.exe")))
