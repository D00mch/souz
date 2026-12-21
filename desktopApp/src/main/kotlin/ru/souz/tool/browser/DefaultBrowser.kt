package ru.souz.tool.browser

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import ru.souz.tool.BadInputException
import ru.souz.tool.ToolRunBashCommand
import ru.souz.tool.application.WindowsApplications

private val httpHandlerRolePattern =
    "<key>LSHandlerRoleAll</key>\\s*<string>(.*?)</string>".toRegex(RegexOption.DOT_MATCHES_ALL)

fun ToolRunBashCommand.detectDefaultBrowser(): BrowserType {
    val cmd = "plutil -convert xml1 -o - ~/Library/Preferences/com.apple.LaunchServices/com.apple.launchservices.secure.plist"
    val xmlOutput = sh(cmd)

    val bundleId = parsePlistForHttpHandler(xmlOutput) ?: "com.apple.Safari" // Если настройки нет, по умолчанию это Safari

    return when {
        bundleId.contains("chrome", ignoreCase = true) -> BrowserType.CHROME
        bundleId.contains("safari", ignoreCase = true) -> BrowserType.SAFARI
        else -> BrowserType.OTHER
    }
}

private fun parsePlistForHttpHandler(xml: String): String? {
    val dicts = xml.split("</dict>")

    for (dict in dicts) {
        if (dict.contains("<key>LSHandlerURLScheme</key>") &&
            dict.contains("<string>http</string>")) {

            val match = httpHandlerRolePattern.find(dict)

            if (match != null) {
                return match.groupValues[1]
            }
        }
    }
    return null
}

enum class BrowserType {
    SAFARI, CHROME, EDGE, OTHER, UNKNOWN
}

val BrowserType.prettyName
    get() = when (this) {
        BrowserType.CHROME -> "Google Chrome"
        BrowserType.SAFARI -> "Safari"
        BrowserType.EDGE -> "Microsoft Edge"
        else -> "Unknown" // Fallback для UNKNOWN или OTHER
    }

internal fun detectWindowsDefaultBrowser(): BrowserType {
    fun readProgId(scheme: String): String? {
        val key = "Software\\Microsoft\\Windows\\Shell\\Associations\\UrlAssociations\\$scheme\\UserChoice"
        val user = WinReg.HKEY_CURRENT_USER
        return if (Advapi32Util.registryValueExists(user, key, "ProgId")) {
            Advapi32Util.registryGetStringValue(user, key, "ProgId")
        } else {
            null
        }
    }
    return windowsBrowserFromProgId(readProgId("https") ?: readProgId("http"))
}

internal fun windowsBrowserFromProgId(progId: String?): BrowserType = when {
    progId.isNullOrBlank() -> BrowserType.UNKNOWN
    progId.equals("ChromeHTML", ignoreCase = true) -> BrowserType.CHROME
    progId.equals("MSEdgeHTM", ignoreCase = true) -> BrowserType.EDGE
    else -> BrowserType.OTHER
}

internal fun openWindowsDefaultBrowser(apps: WindowsApplications) {
    val browser = detectWindowsDefaultBrowser()
    val supported = browser == BrowserType.CHROME || browser == BrowserType.EDGE
    if (!supported || !apps.launchInstalled(browser.prettyName)) {
        throw BadInputException("The default Chrome or Edge installation could not be found.")
    }
}

fun main() {
    println(ToolRunBashCommand.detectDefaultBrowser())
}
