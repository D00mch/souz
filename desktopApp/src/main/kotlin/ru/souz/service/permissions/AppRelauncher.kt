package ru.souz.service.permissions

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.system.exitProcess

object AppRelauncher {
    private const val ARGUMENT_FILE_PROPERTY = "souz.desktop.relaunch.args"
    private const val ARGUMENT_FILE_PREFIX = "souz-desktop-relaunch-"
    private val log = LoggerFactory.getLogger(AppRelauncher::class.java)

    fun relaunch(): Boolean = try {
        val packagedApp = System.getProperty("jpackage.app-path")?.takeIf(String::isNotBlank)
        when {
            packagedApp != null -> startPackaged(Path.of(packagedApp))
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> startWindowsSource()
            else -> ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                System.getProperty("sun.java.command"),
            ).start()
        }
        log.info("Relaunch process started, exiting current process")
        exitProcess(0)
    } catch (error: Exception) {
        log.error("Failed to relaunch application", error)
        false
    }

    private fun startPackaged(app: Path) {
        val command = if (Files.isDirectory(app) && app.extension.equals("app", ignoreCase = true)) {
            listOf("open", "-n", app.toString())
        } else {
            listOf(app.toString())
        }
        ProcessBuilder(command).start()
    }

    private fun startWindowsSource() {
        val args = Files.createTempFile(ARGUMENT_FILE_PREFIX, ".args")
        try {
            writeWindowsSourceArguments(args, System.getProperty("java.class.path"))
            val java = Path.of(System.getProperty("java.home"), "bin", "javaw.exe")
            ProcessBuilder(java.toString(), "@${args.toAbsolutePath()}").start()
        } catch (error: Exception) {
            runCatching { Files.deleteIfExists(args) }
            throw error
        }
    }

    internal fun writeWindowsSourceArguments(file: Path, classpath: String) {
        // The Compose classpath can exceed the Windows CreateProcess command length.
        val argumentFile = file.toAbsolutePath()
        val arguments = listOf(
            "-D$ARGUMENT_FILE_PROPERTY=$argumentFile",
            "-Djava.io.tmpdir=${argumentFile.parent}",
            "-Duser.home=${System.getProperty("user.home")}",
            "-cp",
            classpath,
            "ru.souz.MainKt",
        )
        Files.writeString(file, arguments.joinToString("\n", postfix = "\n") { argument ->
            "\"" + argument.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        })
    }

    internal fun removeConsumedArguments() {
        val argumentFile = System.clearProperty(ARGUMENT_FILE_PROPERTY) ?: return
        runCatching {
            val file = Path.of(argumentFile).toAbsolutePath().normalize()
            val temp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()
            if (file.parent == temp && file.fileName.toString().startsWith(ARGUMENT_FILE_PREFIX) && file.extension == "args") {
                Files.deleteIfExists(file)
            }
        }.onFailure { log.warn("Failed to remove the relaunch argument file", it) }
    }
}
