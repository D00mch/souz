package ru.souz.runtime.sandbox.local

import ru.souz.paths.DefaultSouzPaths
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Comparator
import java.util.HexFormat
import java.util.zip.ZipFile

private const val directoryProperty = "souz.windowsPortableGit"
private const val archiveProperty = "souz.windowsPortableGitArchive"

internal val packagedWindowsGit: Path? by lazy {
    val archive = System.getProperty(archiveProperty)
    if (archive != null) {
        val cache = DefaultSouzPaths().stateRoot.resolve("native/portable-git")
        unpackWindowsPortableGit(Path.of(archive), cache)
    } else {
        System.getProperty(directoryProperty)?.let(Path::of)?.takeIf(::isGitDistribution)
    }
}

internal fun unpackWindowsPortableGit(archive: Path, cache: Path): Path {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(archive), digest).use { input ->
        input.transferTo(OutputStream.nullOutputStream())
    }
    Files.createDirectories(cache)
    val target = cache.resolve(HexFormat.of().formatHex(digest.digest()))
    if (isGitDistribution(target)) return target

    val staging = Files.createTempDirectory(cache, ".unpack-")
    try {
        ZipFile(archive.toFile()).use { zip ->
            for (entry in zip.entries()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Portable Git extraction cancelled")
                val entryPath = staging.resolve(entry.name).normalize()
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
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (error: IOException) {
            if (!isGitDistribution(target)) throw error
        }
        return target
    } finally {
        if (Files.exists(staging)) {
            Files.walk(staging).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }
}

private fun isGitDistribution(directory: Path): Boolean =
    Files.isRegularFile(directory.resolve("usr/bin/bash.exe")) &&
        Files.isRegularFile(directory.resolve("LICENSE.txt")) &&
        (Files.isRegularFile(directory.resolve("ucrt64/bin/git.exe")) ||
            Files.isRegularFile(directory.resolve("mingw64/bin/git.exe")))
