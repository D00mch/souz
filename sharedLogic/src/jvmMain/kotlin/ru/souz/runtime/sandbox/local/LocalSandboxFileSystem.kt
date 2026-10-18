package ru.souz.runtime.sandbox.local

import org.slf4j.Logger
import ru.souz.db.SettingsProvider
import ru.souz.runtime.sandbox.SandboxFileSystem
import ru.souz.runtime.sandbox.SandboxPathInfo
import ru.souz.runtime.sandbox.SandboxRuntimePaths
import ru.souz.runtime.sandbox.movePath
import ru.souz.runtime.sandbox.uniqueTrashTarget
import ru.souz.tool.BadInputException
import ru.souz.runtime.files.ForbiddenFolder
import java.awt.Desktop
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal class LocalSandboxFileSystem(
    private val settingsProvider: SettingsProvider,
    override val runtimePaths: SandboxRuntimePaths,
) : SandboxFileSystem {
    private val homeRoot: Path = runCatching {
        Path.of(runtimePaths.homePath).toRealPath()
    }.getOrElse {
        Path.of(runtimePaths.homePath).toAbsolutePath().normalize()
    }

    override fun resolvePath(rawPath: String): SandboxPathInfo {
        val cleaned = cleanRawPath(rawPath)
        if (cleaned.isEmpty()) {
            throw BadInputException("Path must not be blank")
        }
        val expanded = expandUserFacingPath(cleaned)
        val candidate = Path.of(expanded).let { if (it.isAbsolute) it else it.toAbsolutePath() }.normalize()
        val infoPath = if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            runCatching { candidate.toRealPath() }.getOrElse { candidate }
        } else {
            candidate
        }
        val attributes = readAttributes(infoPath)
        return SandboxPathInfo(
            rawPath = rawPath,
            path = infoPath.toString(),
            name = infoPath.fileName?.toString().orEmpty(),
            parentPath = infoPath.parent?.toString(),
            exists = attributes != null,
            isDirectory = attributes?.isDirectory == true,
            isRegularFile = attributes?.isRegularFile == true,
            isSymbolicLink = Files.isSymbolicLink(candidate),
            sizeBytes = attributes?.size(),
        )
    }

    override fun isPathSafe(path: SandboxPathInfo): Boolean = isPathSafe(path, forbiddenPaths().map(Path::of))

    private fun isPathSafe(path: SandboxPathInfo, forbidden: List<Path>): Boolean {
        val candidate = Path.of(path.path).normalize()
        val effectiveCandidate = resolveEffectivePath(candidate) ?: return false
        return effectiveCandidate.startsWith(homeRoot) && forbidden.none(effectiveCandidate::startsWith)
    }

    override fun forbiddenPaths(): List<String> {
        return settingsProvider.forbiddenFolders.mapNotNull { raw ->
            val cleaned = cleanRawPath(raw)
            if (cleaned.isBlank()) return@mapNotNull null
            val expanded = expandUserFacingPath(cleaned)
            val path = Path.of(expanded).let { if (it.isAbsolute) it else homeRoot.resolve(it) }.normalize()
            val canonical = runCatching {
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                    path.toRealPath()
                } else {
                    path
                }
            }.getOrDefault(path)
            if (!canonical.startsWith(homeRoot)) return@mapNotNull null
            canonical.toString()
        }.distinct()
    }

    override fun readBytes(path: SandboxPathInfo): ByteArray {
        requireReadableFile(path)
        return Files.readAllBytes(Path.of(path.path))
    }

    override fun readText(path: SandboxPathInfo): String = readBytes(path).toString(StandardCharsets.UTF_8)

    override fun openInputStream(path: SandboxPathInfo): InputStream {
        requireReadableFile(path)
        return Files.newInputStream(Path.of(path.path))
    }

    override fun localPathOrNull(path: SandboxPathInfo): Path? {
        if (!isPathSafe(path)) {
            throw ForbiddenFolder(path.rawPath)
        }
        return Path.of(path.path)
    }

    override fun writeBytes(path: SandboxPathInfo, content: ByteArray) {
        val filePath = resolveWritablePath(path)
        filePath.parent?.let(Files::createDirectories)
        Files.write(filePath, content)
    }

    override fun writeText(path: SandboxPathInfo, content: String) {
        val filePath = resolveWritablePath(path)
        filePath.parent?.let(Files::createDirectories)
        Files.writeString(filePath, content, StandardCharsets.UTF_8)
    }

    override fun writeTextAtomically(path: SandboxPathInfo, content: String, logger: Logger) {
        val filePath = resolveWritablePath(path)
        val parent = filePath.parent ?: throw BadInputException("File has no parent directory")
        Files.createDirectories(parent)
        val tempPath = Files.createTempFile(parent, "${path.name}.", ".tmp")
        try {
            Files.writeString(tempPath, content, StandardCharsets.UTF_8)
            movePath(tempPath, filePath, replaceExisting = true, logger = logger)
        } finally {
            Files.deleteIfExists(tempPath)
        }
    }

    override fun createDirectory(path: SandboxPathInfo) {
        Files.createDirectories(resolveWritablePath(path))
    }

    override fun delete(path: SandboxPathInfo, recursively: Boolean) {
        requireSafePath(path)
        if (!path.exists) {
            return
        }

        val sourcePath = Path.of(path.path)
        if (!recursively || path.isSymbolicLink || !path.isDirectory) {
            Files.deleteIfExists(sourcePath)
            return
        }

        Files.walk(sourcePath).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { current ->
                Files.deleteIfExists(current)
            }
        }
    }

    override fun listDescendants(
        root: SandboxPathInfo,
        maxDepth: Int,
        includeHidden: Boolean,
    ): List<SandboxPathInfo> {
        val rootPath = Path.of(root.path)
        requireSafePath(root)
        if (!root.exists || !root.isDirectory) {
            throw BadInputException("Invalid directory path: ${root.rawPath}")
        }

        require(maxDepth > 0) { "Directory walk depth must be positive" }
        val forbidden = forbiddenPaths().map(Path::of)
        val descendants = ArrayList<SandboxPathInfo>()
        fun hidden(dir: Path) = !includeHidden && dir.fileName.toString().startsWith('.')

        // Walk resolved targets but keep the caller's path through each directory link.
        fun walk(realRoot: Path, listedRoot: Path, depth: Int, linkParents: List<Path>) {
            fun listedPath(real: Path) =
                if (realRoot == listedRoot) real else listedRoot.resolve(realRoot.relativize(real))

            fun addResolved(real: Path) {
                val listed = listedPath(real)
                val info = resolvePath(listed.toString())
                if (!isPathSafe(info, forbidden)) return
                val remaining = depth - (real.nameCount - realRoot.nameCount)
                val descend = info.isDirectory && remaining > 0
                if (descend && hidden(listed)) return
                descendants += info
                if (!descend) return

                // A link may point to any ancestor, including one between two links.
                val target = Path.of(info.path)
                val parents = linkParents.plusElement(real.parent)
                if (parents.none { it.startsWith(target) }) walk(target, listed, remaining, parents)
            }

            Files.walkFileTree(realRoot, emptySet(), depth, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir == realRoot) return FileVisitResult.CONTINUE
                    if (attrs.isOther) {
                        // Windows junction or another reparse point.
                        addResolved(dir)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    if (hidden(dir) || forbidden.any(dir::startsWith)) return FileVisitResult.SKIP_SUBTREE
                    descendants += plainPathInfo(listedPath(dir), dir, attrs)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    when {
                        attrs.isSymbolicLink || attrs.isOther -> addResolved(file)
                        forbidden.none(file::startsWith) -> descendants += plainPathInfo(listedPath(file), file, attrs)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (file != realRoot) addResolved(file)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        walk(rootPath, rootPath, maxDepth, emptyList())
        return descendants
    }

    private fun plainPathInfo(listed: Path, real: Path, attrs: BasicFileAttributes) = SandboxPathInfo(
        rawPath = listed.toString(),
        path = real.toString(),
        name = real.fileName.toString(),
        parentPath = real.parent?.toString(),
        exists = true,
        isDirectory = attrs.isDirectory,
        isRegularFile = attrs.isRegularFile,
        isSymbolicLink = false,
        sizeBytes = attrs.size(),
    )

    override fun move(
        source: SandboxPathInfo,
        destination: SandboxPathInfo,
        replaceExisting: Boolean,
        createParents: Boolean,
        logger: Logger?,
    ) {
        requireSafePath(source)
        if (!source.exists) {
            throw BadInputException("Invalid path: ${source.rawPath}")
        }
        val destinationPath = resolveWritablePath(destination)
        if (createParents) {
            destinationPath.parent?.let(Files::createDirectories)
        }
        movePath(
            sourcePath = Path.of(source.path),
            destinationPath = destinationPath,
            replaceExisting = replaceExisting,
            logger = logger,
        )
    }

    override fun moveToTrash(path: SandboxPathInfo, logger: Logger?): SandboxPathInfo {
        requireSafePath(path)
        if (!path.exists) {
            throw BadInputException("Invalid path: ${path.rawPath}")
        }
        val sourcePath = Path.of(path.path)
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)) {
            val moved = Desktop.getDesktop().moveToTrash(sourcePath.toFile())
            if (moved) {
                return resolvePath(path.path)
            }
            logger?.warn("Desktop trash operation reported failure for {}", path.path)
        }

        val trashDirectory = resolveTrashDirectory()
        val destination = uniqueTrashTarget(trashDirectory, sourcePath.fileName.toString())
        movePath(
            sourcePath = sourcePath,
            destinationPath = destination,
            replaceExisting = false,
            logger = logger,
        )
        return resolvePath(destination.toString())
    }

    private fun requireReadableFile(path: SandboxPathInfo) {
        requireSafePath(path)
        if (!path.exists || !path.isRegularFile) {
            throw BadInputException("Invalid file path: ${path.rawPath}")
        }
    }

    private fun requireSafePath(path: SandboxPathInfo) {
        if (!isPathSafe(path)) {
            throw ForbiddenFolder(path.rawPath)
        }
    }

    private fun resolveWritablePath(path: SandboxPathInfo): Path {
        val candidate = Path.of(path.path).normalize()
        val effectiveCandidate = resolveEffectivePath(candidate)
            ?: throw BadInputException("Invalid path: ${path.rawPath}")
        if (!effectiveCandidate.startsWith(homeRoot) ||
            forbiddenPaths().map(Path::of).any(effectiveCandidate::startsWith)
        ) {
            throw ForbiddenFolder(path.rawPath)
        }
        return effectiveCandidate
    }

    private fun cleanRawPath(rawPath: String): String = rawPath
        .trim()
        .removeSurrounding("`")
        .removeSurrounding("\"")
        .removeSurrounding("'")
        .removePrefix("file://")
        .trim()

    private fun expandUserFacingPath(path: String): String {
        val home = runtimePaths.homePath
        val expanded = when {
            path.startsWith("~") -> path.replaceFirst("~", home)
            path.startsWith("\$HOME") -> path.replaceFirst("\$HOME", home)
            path == "home" -> home
            else -> path
        }
        return when {
            expanded.contains(home) -> expanded
            runCatching { Files.exists(Path.of(expanded)) }.getOrDefault(false) -> expanded
            Path.of(expanded).isAbsolute -> expanded
            else -> homeRoot.resolve(path).normalize().toString()
        }
    }

    private fun readAttributes(path: Path): BasicFileAttributes? =
        runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()

    private fun resolveEffectivePath(candidate: Path): Path? {
        val normalized = candidate.toAbsolutePath().normalize()
        val existingAncestor = generateSequence(normalized) { it.parent }
            .firstOrNull { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
            ?: return normalized
        val relativeSuffix = existingAncestor.relativize(normalized)
        val resolvedAncestor = runCatching {
            existingAncestor.toRealPath()
        }.getOrElse {
            existingAncestor.toAbsolutePath().normalize()
        }
        if (relativeSuffix.toString().isNotEmpty() && !Files.isDirectory(resolvedAncestor)) {
            return null
        }
        return resolvedAncestor.resolve(relativeSuffix).normalize()
    }

    private fun resolveTrashDirectory(): Path {
        val candidates = listOf(
            homeRoot.resolve(".Trash"),
            homeRoot.resolve(".local/share/Trash/files"),
            Path.of(System.getProperty("java.io.tmpdir")).resolve("souz-trash"),
        )
        return candidates.firstOrNull { candidate ->
            runCatching {
                Files.createDirectories(candidate)
                true
            }.getOrDefault(false)
        } ?: throw BadInputException("Unable to resolve Trash directory")
    }

}
