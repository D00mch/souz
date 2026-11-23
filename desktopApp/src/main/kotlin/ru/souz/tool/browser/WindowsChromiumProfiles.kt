package ru.souz.tool.browser

import com.fasterxml.jackson.databind.JsonNode
import org.sqlite.SQLiteConfig
import ru.souz.llms.restJsonMapper
import java.nio.file.Files
import java.nio.file.Path

internal class WindowsChromiumProfiles(private val localAppData: Path?) {
    fun history(browser: BrowserType, count: Int): String {
        val history = profileFile(browser, "History") ?: return ""
        val config = SQLiteConfig().apply {
            setReadOnly(true)
            setBusyTimeout(1_000)
        }
        return config.createConnection("jdbc:sqlite:$history").use { connection ->
            connection.prepareStatement(
                """
                SELECT datetime((last_visit_time / 1000000) - 11644473600, 'unixepoch', 'localtime'), url, title
                FROM urls
                WHERE url LIKE 'https://%' OR url LIKE 'http://%'
                ORDER BY last_visit_time DESC
                LIMIT ?
                """.trimIndent(),
            ).use { statement ->
                statement.setInt(1, count.coerceIn(0, 250))
                statement.executeQuery().use { rows ->
                    buildString {
                        while (rows.next()) {
                            val title = rows.getString(3).orEmpty().replace(lineBreaks, " ")
                            appendLine("${rows.getString(1)}|${rows.getString(2)}|$title")
                        }
                    }.trimEnd()
                }
            }
        }
    }

    fun bookmarks(browser: BrowserType, count: Int): String {
        val bookmarks = profileFile(browser, "Bookmarks") ?: return "[]"
        val roots = readJson(bookmarks).path("roots")
        val pending = ArrayDeque<JsonNode>()
        roots.elements().forEachRemaining(pending::addLast)
        val results = mutableListOf<Map<String, String>>()
        while (pending.isNotEmpty() && results.size < count) {
            val item = pending.removeFirst()
            val url = item.path("url").asText()
            if (item.path("type").asText() == "url" &&
                (url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true))
            ) {
                results += mapOf("name" to item.path("name").asText(), "url" to url)
            } else {
                item.path("children").elements().forEachRemaining(pending::addLast)
            }
        }
        return restJsonMapper.writeValueAsString(results)
    }

    private fun profileFile(browser: BrowserType, fileName: String): Path? {
        val browserPath = when (browser) {
            BrowserType.CHROME -> "Google/Chrome/User Data"
            BrowserType.EDGE -> "Microsoft/Edge/User Data"
            else -> return null
        }
        val root = localAppData?.resolve(browserPath)?.takeIf { Files.isDirectory(it) }?.toRealPath() ?: return null
        val stateFile = root.resolve("Local State")
        val lastProfile = if (Files.isRegularFile(stateFile)) {
            readJson(stateFile).path("profile").path("last_used").asText()
        } else {
            ""
        }
        val profile = lastProfile.takeIf { profileName.matches(it) } ?: "Default"
        val file = root.resolve(profile).resolve(fileName)
        return file.takeIf { Files.isRegularFile(it) }?.toRealPath()?.takeIf { it.startsWith(root) }
    }

    private fun readJson(file: Path): JsonNode =
        Files.newInputStream(file).use { restJsonMapper.readTree(it) }

    private companion object {
        val profileName = Regex("Default|Profile [0-9]+")
        val lineBreaks = Regex("[\\r\\n]+")
    }
}
