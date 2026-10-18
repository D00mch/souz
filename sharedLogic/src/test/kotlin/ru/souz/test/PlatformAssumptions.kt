package ru.souz.test

import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assumptions.assumeFalse

private val isWindows = System.getProperty("os.name").startsWith("Windows")

/** The local sandbox runs shell scripts only on POSIX hosts; Windows hosts need the Docker sandbox for them. */
fun assumeLocalShellScripts() =
    assumeFalse(isWindows, "Local shell scripts are unsupported on Windows hosts; use the Docker sandbox.")

/** A directory link: a symbolic link on POSIX hosts, a junction on Windows, which needs no Developer Mode. */
fun createDirectoryLink(link: Path, target: Path): Path {
    if (!isWindows) return Files.createSymbolicLink(link, target)
    val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "mklink /J failed: $output" }
    return link
}

/** Windows creates symbolic links only with Developer Mode or elevation. */
fun createSymbolicLinkOrSkip(link: Path, target: Path): Path = try {
    Files.createSymbolicLink(link, target)
} catch (error: FileSystemException) {
    assumeFalse(isWindows, "Enable Windows Developer Mode to run symbolic-link tests: ${error.message}")
    throw error
}
