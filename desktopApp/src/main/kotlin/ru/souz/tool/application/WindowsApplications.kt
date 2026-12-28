package ru.souz.tool.application

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.sun.jna.platform.win32.COM.util.Factory
import com.sun.jna.platform.win32.COM.util.IDispatch
import com.sun.jna.platform.win32.COM.util.annotation.ComMethod
import com.sun.jna.platform.win32.COM.util.annotation.ComObject
import com.sun.jna.platform.win32.COM.util.annotation.ComProperty
import com.sun.jna.platform.win32.User32
import com.sun.jna.ptr.IntByReference
import ru.souz.tool.BadInputException
import java.awt.Desktop
import java.net.URI
import java.nio.file.Path

class WindowsApplications {
    internal fun installed(): List<WindowsApp> =
        withAppsFolder { rows -> rows.map { it.first }.sortedBy { it.name.lowercase() } }

    internal fun running(): List<WindowsApp> {
        val user = User32.INSTANCE
        val pids = linkedSetOf<Long>()
        user.EnumWindows({ window, _ ->
            if (user.IsWindowVisible(window) && user.GetWindowTextLength(window) > 0) {
                val owner = IntByReference()
                if (user.GetWindowThreadProcessId(window, owner) != 0 && owner.value != 0) {
                    pids += Integer.toUnsignedLong(owner.value)
                }
            }
            true
        }, null)
        return pids.mapNotNull { pid ->
            val process = ProcessHandle.of(pid).orElse(null) ?: return@mapNotNull null
            val path = process.info().command().orElse(null) ?: return@mapNotNull null
            val executable = Path.of(path).fileName.toString()
            WindowsApp(path, executable.substringBeforeLast('.'), pid)
        }.sortedBy { it.name.lowercase() }
    }

    internal fun launchInstalled(target: String): Boolean = withAppsFolder { rows ->
        val exactId = rows.firstOrNull { (app, _) -> app.id.equals(target, ignoreCase = true) }
        val item = exactId ?: run {
            val names = rows.filter { (app, _) ->
                app.name.equals(target, ignoreCase = true) ||
                    app.id.startsWith("Microsoft.WindowsNotepad_", ignoreCase = true) &&
                    target.equals("Notepad", ignoreCase = true)
            }
            if (names.size > 1) throw BadInputException("Choose an installed application ID from ShowApps.")
            names.singleOrNull()
        }
        item?.second?.invokeDefault()
        item != null
    }

    internal fun openPath(path: Path) {
        Desktop.getDesktop().open(path.toFile())
    }

    internal fun openUrl(uri: URI) {
        Desktop.getDesktop().browse(uri)
    }

    private fun <T> withAppsFolder(action: (List<Pair<WindowsApp, ShellAppItem>>) -> T): T {
        val factory = Factory()
        try {
            val shell = factory.createObject(ShellApplication::class.java)
            val items = checkNotNull(shell.appsFolder("shell:AppsFolder")) { "Windows AppsFolder is unavailable" }.items()
            val rows = (0 until items.count()).mapNotNull { index ->
                val item = items.item(index) ?: return@mapNotNull null
                val id = item.path()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val name = item.name()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                WindowsApp(id, name) to item
            }.distinctBy { (app, _) -> app.id.lowercase() }
            return action(rows)
        } finally {
            try {
                factory.disposeAll()
            } finally {
                factory.comThread.terminate(1_000)
            }
        }
    }
}

@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class WindowsApp(
    @field:JsonProperty("app-bundle-id") val id: String,
    @field:JsonProperty("app-name") val name: String,
    @field:JsonProperty("app-pid") val pid: Long? = null,
)

@ComObject(progId = "Shell.Application")
internal interface ShellApplication : IDispatch {
    @ComMethod(name = "NameSpace")
    fun appsFolder(path: String): ShellAppsFolder?
}

internal interface ShellAppsFolder : IDispatch {
    @ComMethod(name = "Items")
    fun items(): ShellAppItems
}

internal interface ShellAppItems : IDispatch {
    @ComProperty(name = "Count")
    fun count(): Int

    @ComMethod(name = "Item")
    fun item(index: Int): ShellAppItem?
}

internal interface ShellAppItem : IDispatch {
    @ComProperty(name = "Name")
    fun name(): String?

    @ComProperty(name = "Path")
    fun path(): String?

    @ComMethod(name = "InvokeVerb")
    fun invokeDefault()
}
