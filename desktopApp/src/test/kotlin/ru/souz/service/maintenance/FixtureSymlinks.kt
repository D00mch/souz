package ru.souz.service.maintenance

import org.opentest4j.TestAbortedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path

internal fun requireFixtureSymlink(link: Path, target: Path): Path = try {
    Files.createSymbolicLink(link, target)
} catch (failure: FileSystemException) {
    // Windows can deny symlink creation on NTFS without a specific exception type.
    if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ||
        failure.javaClass != FileSystemException::class.java ||
        !Files.isDirectory(link.parent) || !Files.exists(target)
    ) {
        throw failure
    }
    throw TestAbortedException("Symbolic links unavailable in the Windows test profile", failure)
}
