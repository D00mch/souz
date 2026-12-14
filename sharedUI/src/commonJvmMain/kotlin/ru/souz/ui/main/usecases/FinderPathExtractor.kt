package ru.souz.ui.main.usecases

import ru.souz.runtime.files.FilesToolUtil
import ru.souz.ui.common.FileSystemPathMetadataProvider
import ru.souz.ui.common.PathMetadataProvider
import ru.souz.ui.main.FinderPathItem
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.InvalidPathException

class FinderPathExtractor(
    private val filesToolUtil: FilesToolUtil,
    private val pathMetadataProvider: PathMetadataProvider = FileSystemPathMetadataProvider(),
) {
    // POSIX starts (`/`, `~/`, `$HOME/`) and Windows starts (`C:\`, `C:/`, `~\`).
    private val pathStart = """(?:~[/\\]|/|[$]HOME/|[A-Za-z]:[/\\])"""
    private val quotedPathPattern = Regex("""["']($pathStart[^"'\r\n]+)["']""")
    private val markdownLinkPathPattern = Regex("""\[[^\]]+]\(($pathStart[^)]+)\)""")
    private val inlineCodePathPattern = Regex("""`($pathStart[^`\r\n]+)`""")
    private val rawPathPattern = Regex("""(?<![A-Za-z0-9._~:/-])($pathStart[^\s`"'<>|]+)""")
    private val lineTailPathPattern = Regex("""(^|\s)($pathStart.+)$""")
    private val trailingChars = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '"', '\'')

    fun extract(content: String): List<FinderPathItem> =
        extractExistingPaths(content).map { path ->
            FinderPathItem(
                path = path,
                displayName = pathMetadataProvider.displayName(path),
                isDirectory = pathMetadataProvider.isDirectory(path)
            )
        }

    private fun extractExistingPaths(content: String): List<String> {
        if (content.isBlank()) return emptyList()

        val candidates = LinkedHashSet<String>()

        quotedPathPattern.findAll(content).forEach { candidates += it.groupValues[1] }
        markdownLinkPathPattern.findAll(content).forEach { candidates += it.groupValues[1] }
        inlineCodePathPattern.findAll(content).forEach { candidates += it.groupValues[1] }
        rawPathPattern.findAll(content).forEach { candidates += it.groupValues[1] }

        content.lineSequence().forEach { line ->
            lineTailPathPattern.find(line)
                ?.groupValues
                ?.getOrNull(2)
                ?.takeIf { it.isNotBlank() }
                ?.let { candidates += it }
        }

        return candidates
            .asSequence()
            .mapNotNull(::resolveExistingPath)
            .distinctBy { it.lowercase() }
            .toList()
    }

    private fun resolveExistingPath(rawCandidate: String): String? {
        val candidate = trimPathCandidate(decodePathCandidate(rawCandidate).trim().removeSurrounding("`"))
        if (candidate.isBlank()) return null
        val normalizedCandidate = try {
            filesToolUtil.applyDefaultEnvs(candidate)
        } catch (_: InvalidPathException) {
            return null
        }

        val attempts = LinkedHashSet<String>()
        attempts += normalizedCandidate

        if (normalizedCandidate.contains(' ')) {
            var trimmed = normalizedCandidate
            while (trimmed.contains(' ')) {
                trimmed = trimmed.substringBeforeLast(' ').trimEnd()
                if (trimmed.isBlank()) break
                attempts += trimPathCandidate(trimmed)
            }
        }

        return attempts
            .asSequence()
            .mapNotNull { pathMetadataProvider.normalizePath(it) }
            .filter { it != "/" && pathMetadataProvider.exists(it) }
            .maxByOrNull { it.length }
    }

    private fun trimPathCandidate(candidate: String): String {
        val trimmed = candidate.trim().trimEnd { it != '.' && it in trailingChars }
        if (trimmed.endsWith("/..") || trimmed.endsWith("\\..")) return trimmed
        return trimmed.trimEnd { it in trailingChars }
    }

    private fun decodePathCandidate(candidate: String): String {
        val unescapedSpaces = candidate.replace("\\ ", " ")
        if (!unescapedSpaces.contains('%')) return unescapedSpaces

        val encodedPlusSafe = unescapedSpaces.replace("+", "%2B")
        return runCatching {
            URLDecoder.decode(encodedPlusSafe, StandardCharsets.UTF_8)
        }.getOrDefault(unescapedSpaces)
    }
}
