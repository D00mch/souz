package ru.souz.tool.application

import ru.souz.llms.ToolInvocationMeta

import org.slf4j.LoggerFactory
import ru.souz.db.ConfigStore
import ru.souz.db.SettingsProviderImpl
import ru.souz.tool.*
import ru.souz.tool.desktop.ToolOpenFolder
import ru.souz.tool.files.findFolderPaths
import ru.souz.runtime.sandbox.SandboxPathInfo
import kotlin.io.path.extension
import ru.souz.runtime.files.FilesToolUtil
import java.awt.Desktop
import java.io.File
import java.net.URI

class ToolOpen(
    private val bash: ToolRunBashCommand,
    private val filesToolUtil: FilesToolUtil,
    private val windowsApplications: WindowsApplications? = null,
) : ToolSetup<ToolOpen.Input> {
    private val l = LoggerFactory.getLogger(ToolOpen::class.java)

    data class Input(
        @InputParamDescription("Installed application ID, like `com.jetbrains.intellij.ce`, " +
                "path to a file or folder like `app/file/folder`, or just a name like `Downloads`")
        val target: String
    )

    override val name: String = "Open"
    override val description: String = if (windowsApplications != null) {
        "Opens an installed app, a local permitted file or folder, or an HTTP(S) URL. Use ShowApps for installed application IDs."
    } else "Opens apps, files or folders. If you have two candidates to open, choose" +
            " the one with the shortest path, but tell the user that there are other options." +
            " before run application, you must check if the app is installed on the system and its app-bundle-id."

    override val fewShotExamples = if (windowsApplications != null) listOf(
        FewShotExample(request = "Open Notepad", params = mapOf("target" to "Notepad")),
        FewShotExample(request = "Open my Downloads folder", params = mapOf("target" to "Downloads")),
    ) else listOf(
        FewShotExample(
            request = "Открой Safari",
            params = mapOf("target" to "com.apple.Safari")
        ),
        FewShotExample(
            request = "Запусти погоду",
            params = mapOf("target" to "/System/Applications/Weather.app")
        ),
        FewShotExample(
            request = "Открой загрузки",
            params = mapOf("target" to "~/path/to/Downloads")
        ),
        FewShotExample(
            request = "Открой Телеграм",
            params = mapOf("target" to "ru.keepcoder.Telegram")
        ),
    )

    override val returnParameters = ReturnParameters(
        properties = mapOf(
            "result" to ReturnProperty("string", "Operation status")
        )
    )


    override fun invoke(input: Input, meta: ToolInvocationMeta): String {
        windowsApplications?.let { return openOnWindows(it, input.target.trim(), meta) }
        val target = input.target
            .replace("\n","")
            .replace("\\r","")
            .replace("\\\n","")
            .replace("\\\\n","")
            .replace("{","")
            .replace("}","")
        val fixedPath = filesToolUtil.applyDefaultEnvs(target)
        val f = File(fixedPath)

        // Dotted folder names can resemble bundle identifiers. Only bypass folder
        // lookup when Launch Services recognizes an installed application.
        if (!target.contains('/') && target.contains('.') && !f.exists()) {
            val registered = bash.javaScript(
                """
                    ObjC.import('AppKit');
                    function run(argv) {
                        var url = $.NSWorkspace.sharedWorkspace.URLForApplicationWithBundleIdentifier(argv[0]);
                        return !url.isNil();
                    }
                """.trimIndent(),
                args = listOf(target),
                timeoutMillis = 10_000,
            ) == "true"
            if (registered) {
                bash.sh("open -b \"\$1\"", target)
                return "Done"
            }
            return ToolOpenFolder(bash, filesToolUtil).invoke(ToolOpenFolder.Input(target), meta)
        }
        // Launch Services owns .app bundles; Desktop.open treats them as documents.
        if (f.isDirectory && f.name.endsWith(".app")) {
            bash.sh("open \"\$1\"", f.path)
            return "Done"
        }
        val desktop = if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null

        if (fixedPath.startsWith("http://") || fixedPath.startsWith("https://")) {
            if (desktop != null && desktop.isSupported(Desktop.Action.BROWSE)) {
                desktop.browse(URI(fixedPath))
                return "Done"
            }
        }

        if (f.exists()) {
            if (desktop != null && desktop.isSupported(Desktop.Action.OPEN)) {
                desktop.open(f) // opens file with default app OR opens folder in file manager
                return "Done"
            }
        }

        return openViaOsFallback(fixedPath, meta)
    }

    private fun openOnWindows(apps: WindowsApplications, target: String, meta: ToolInvocationMeta): String {
        if (target.isEmpty()) throw BadInputException("Target must not be empty.")
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            val uri = URI(target)
            if (uri.host.isNullOrBlank()) throw BadInputException("Expected an HTTP(S) URL with a host.")
            apps.openUrl(uri)
            return "Done"
        }
        if (apps.launchInstalled(target)) return "Done"
        if (target.startsWith("\\\\") || target.startsWith("//")) {
            throw BadInputException("Open requires a local Windows path.")
        }

        val exactPath = filesToolUtil.resolvePath(target, meta)
        if (exactPath.exists) {
            openWindowsPath(apps, exactPath, meta)
            return "Done"
        }

        if (target.any { it == '/' || it == '\\' || it == ':' }) {
            throw BadInputException("No such file, folder or installed application.")
        }
        val matches = filesToolUtil.findFolderPaths(target, meta)
        val chosen = matches.firstOrNull() ?: throw BadInputException("No matching folder or installed application.")
        openWindowsPath(apps, filesToolUtil.resolveSafeExistingDirectory(chosen, meta), meta)
        return if (matches.size == 1) "Done" else "Opened $chosen. Other matching folders are available."
    }

    private fun openWindowsPath(apps: WindowsApplications, path: SandboxPathInfo, meta: ToolInvocationMeta) {
        val local = filesToolUtil.localPathOrNull(path, meta)
            ?: throw BadInputException("Open requires a path on this computer.")
        if (!path.isDirectory && (!path.isRegularFile || local.extension.lowercase() in WINDOWS_EXECUTABLE_EXTENSIONS)) {
            throw BadInputException("Choose an installed application from ShowApps to launch it.")
        }
        apps.openPath(local)
    }

    private companion object {
        val WINDOWS_EXECUTABLE_EXTENSIONS = setOf(
            "exe", "com", "bat", "cmd", "scr", "pif", "cpl", "msc", "reg", "hta",
            "msi", "msp", "msix", "msixbundle", "appx", "appxbundle", "appinstaller",
            "lnk", "url", "application", "appref-ms",
            "ps1", "vbs", "vbe", "js", "jse", "wsf", "wsh", "py", "pyw", "sh", "jar",
        )
    }

    private fun openViaOsFallback(fixedPath: String, meta: ToolInvocationMeta): String = try {
        when {
            fixedPath.contains('/') -> {
                val isDir = !fixedPath.endsWith(".app") && File(fixedPath).isDirectory
                if (isDir) {
                    bash.sh("""open -R "$fixedPath"""")
                } else {
                    bash.sh("""open "$fixedPath"""")
                }
                "Done"
            }

            fixedPath.contains('.') -> {
                if (File(fixedPath).exists()) {
                    bash.sh("""open "$fixedPath"""")
                } else {
                    bash.sh("""open -b "$fixedPath"""")
                }
                "Done"
            }

            else -> {
                ToolOpenFolder(bash, filesToolUtil).invoke(ToolOpenFolder.Input(File(fixedPath).name), meta)
                "Done"
            }
        }
    } catch (e: Exception) {
        l.error("Error opening '$fixedPath': ${e.message}")
        ToolOpenFolder(bash, filesToolUtil).invoke(ToolOpenFolder.Input(File(fixedPath).name), meta)
    }

    override suspend fun suspendInvoke(input: Input, meta: ToolInvocationMeta): String = invoke(input, meta)
}

fun main() {
    val filesToolUtil = FilesToolUtil(SettingsProviderImpl(ConfigStore))
    val result = ToolOpen(ToolRunBashCommand, filesToolUtil).invoke(
        ToolOpen.Input("ru.keepcoder.Telegram"),
        ToolInvocationMeta.localDefault(),
    )
    println(result)
}
