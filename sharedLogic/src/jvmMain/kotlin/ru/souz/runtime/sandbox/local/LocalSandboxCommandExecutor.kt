package ru.souz.runtime.sandbox.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import ru.souz.runtime.sandbox.SandboxCommandExecutor
import ru.souz.runtime.sandbox.SandboxCommandProcessOutputCapture
import ru.souz.runtime.sandbox.SandboxCommandRequest
import ru.souz.runtime.sandbox.SandboxCommandResult
import ru.souz.runtime.sandbox.SandboxCommandRuntime
import ru.souz.runtime.sandbox.SandboxFileSystem
import ru.souz.runtime.sandbox.startSandboxCommandOutputCapture
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal val isWindowsHost = System.getProperty("os.name").startsWith("Windows")
internal const val MSYS_ARGUMENT_LIMIT = 8_186
private const val WINDOWS_PORTABLE_GIT_PROPERTY = "souz.windowsPortableGit"

internal class LocalSandboxCommandExecutor(
    private val fileSystem: SandboxFileSystem,
) : SandboxCommandExecutor {
    override suspend fun execute(request: SandboxCommandRequest): SandboxCommandResult = runInterruptible(Dispatchers.IO) {
        val workingDirectory = request.workingDirectory
            ?.let(fileSystem::resolveExistingDirectory)
            ?.path
        val portableGit = if (isWindowsHost && request.runtime == SandboxCommandRuntime.BASH) {
            System.getProperty(WINDOWS_PORTABLE_GIT_PROPERTY)?.let { Path.of(it) }
                ?.takeIf { Files.isRegularFile(it.resolve("usr/bin/bash.exe")) }
        } else {
            null
        }
        val command = request.toProcessCommand(portableGit)
        // File-backed stdin cannot leave a writer blocked on a child that outlives its parent.
        val input = request.stdin?.let { Files.createTempFile("souz-command-", ".stdin") }
        var job: WindowsJob? = null
        try {
            job = WindowsJob.create()
            if (input != null) Files.writeString(input, request.stdin)
            val process = ProcessBuilder(command).apply {
                workingDirectory?.let { directory(File(it)) }
                input?.let { redirectInput(it.toFile()) }
                redirectErrorStream(false)
                environment().putAll(request.environment)
                if (portableGit != null) {
                    environment()["MSYSTEM"] = if (Files.isRegularFile(portableGit.resolve("ucrt64/bin/git.exe"))) {
                        "UCRT64"
                    } else {
                        "MINGW64"
                    }
                }
            }.start()
            var output: SandboxCommandProcessOutputCapture? = null
            var finished = false
            try {
                job?.assign(process)
                output = process.startSandboxCommandOutputCapture("local-sandbox-command")
                process.outputStream.close()
                finished = request.timeoutMillis?.let { process.waitFor(it, TimeUnit.MILLISECONDS) } ?: run {
                    process.waitFor()
                    true
                }
            } finally {
                // A parent exiting just after a timeout can leave children with redirected streams.
                if (!finished) job?.terminate()
                if (process.isAlive) {
                    // Stop the parent before child exits can resume it into new work.
                    val children = process.descendants().use { it.toList() }
                    process.destroyForcibly()
                    children.forEach { it.destroyForcibly() }
                }
                output?.awaitDrainedOrClose(terminateDescendants = { job?.terminate() })
            }

            SandboxCommandResult(
                exitCode = if (finished) process.exitValue() else -1,
                stdout = output.stdoutText(),
                stderr = output.stderrText(),
                timedOut = !finished,
            )
        } finally {
            job?.close()
            // Windows descendants can retain stdin after their parent exits; cleanup must not mask its result.
            input?.toFile()?.let { if (!it.delete()) it.deleteOnExit() }
        }
    }

    private fun SandboxCommandRequest.toProcessCommand(portableGit: Path?): List<String> {
        val command = when (runtime) {
            SandboxCommandRuntime.PROCESS -> {
                require(command.isNotEmpty()) { "command must not be empty for PROCESS runtime." }
                command
            }

            SandboxCommandRuntime.BASH -> scriptCommand(
                if (isWindowsHost) gitBash(portableGit = portableGit) else "bash",
                "-lc",
                "script is required for BASH runtime.",
                inlineCommandName = "bash",
                // Only Git's login profile puts its programs (`ls`, `cat`, `curl`) on a Windows app's PATH.
                scriptFlags = if (isWindowsHost) listOf("-l") else emptyList(),
            )
            // Windows Python installs ship python.exe; python3.exe there is the Microsoft Store stub.
            SandboxCommandRuntime.PYTHON -> scriptCommand(
                if (isWindowsHost) "python" else "python3",
                "-c",
                "script is required for PYTHON runtime.",
            )
            SandboxCommandRuntime.NODE -> scriptCommand("node", "-e", "script is required for NODE runtime.")
        }
        // Java on Windows passes quotes inside arguments unescaped. PROCESS keeps Java's quoting: its program's
        // parser is unknown, and `cmd /c` reads quotes its own way. Git bash gets every argument quoted, since it
        // expands wildcards in unquoted ones.
        if (!isWindowsHost || runtime == SandboxCommandRuntime.PROCESS) return command
        if (runtime != SandboxCommandRuntime.BASH) {
            return listOf(command.first()) + command.drop(1).map { if ('"' in it) windowsQuoted(it) else it }
        }
        // The MSYS runtime cuts every quoted argument after this many characters.
        require(command.all { it.length <= MSYS_ARGUMENT_LIMIT }) {
            "Git bash on Windows cuts arguments and inline scripts after $MSYS_ARGUMENT_LIMIT characters; " +
                "pass longer text through a script file or stdin."
        }
        return listOf(command.first()) + command.drop(1).map(::msysQuoted)
    }

    private fun SandboxCommandRequest.scriptCommand(
        executable: String,
        inlineFlag: String,
        missingMessage: String,
        inlineCommandName: String? = null,
        scriptFlags: List<String> = emptyList(),
    ): List<String> {
        scriptPath?.let { return listOf(executable) + scriptFlags + fileSystem.resolveExistingFile(it).path + args }
        val command = listOf(executable, inlineFlag, requireNotNull(script) { missingMessage })
        return if (inlineCommandName == null) command + args else command + inlineCommandName + args
    }
}

/**
 * Resolve bundled Bash, then Git for Windows next to `git.exe` on PATH or in an install folder.
 * A plain `bash` command can resolve to the WSL launcher.
 */
fun gitBash(
    path: String? = System.getenv("PATH"),
    programFiles: String? = System.getenv("ProgramFiles"),
    localAppData: String? = System.getenv("LOCALAPPDATA"),
    portableGit: Path? = null,
): String {
    portableGit?.resolve("usr/bin/bash.exe")?.takeIf(Files::isRegularFile)?.let { return it.toString() }
    val pathGitRoots = path.orEmpty().split(File.pathSeparatorChar)
        .mapNotNull { runCatching { Path.of(it) }.getOrNull() }
        .filter { Files.isRegularFile(it.resolve("git.exe")) }
        .flatMap { listOfNotNull(it.parent, it.parent?.parent) }
    val installRoots = listOfNotNull(
        programFiles?.let { Path.of(it, "Git") },
        localAppData?.let { Path.of(it, "Programs", "Git") },
    )
    return (pathGitRoots + installRoots)
        .map { it.resolve("usr").resolve("bin").resolve("bash.exe") }
        .firstOrNull(Files::isRegularFile)
        ?.toString()
        ?: error("Shell-script Skills on Windows need Git for Windows; install it from https://git-scm.com/download/win.")
}

/** MSVCRT rules: backslashes are literal unless they precede a quote. */
private fun windowsQuoted(argument: String): String = buildString {
    append('"')
    var backslashes = 0
    for (char in argument) {
        if (char == '\\') {
            backslashes++
        } else {
            repeat(if (char == '"') backslashes * 2 + 1 else backslashes) { append('\\') }
            append(char)
            backslashes = 0
        }
    }
    repeat(backslashes * 2) { append('\\') }
    append('"')
}

/** The MSYS runtime also turns a doubled backslash inside quotes into one, so every backslash is escaped. */
private fun msysQuoted(argument: String): String =
    "\"" + argument.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
