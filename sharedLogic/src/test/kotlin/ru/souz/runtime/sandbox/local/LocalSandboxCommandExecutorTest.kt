package ru.souz.runtime.sandbox.local

import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import ru.souz.db.SettingsProvider
import ru.souz.runtime.sandbox.SANDBOX_COMMAND_OUTPUT_LIMIT_BYTES
import ru.souz.runtime.sandbox.SANDBOX_COMMAND_OUTPUT_TRUNCATION_PREFIX
import ru.souz.runtime.sandbox.SandboxCommandRequest
import ru.souz.runtime.sandbox.SandboxCommandResult
import ru.souz.runtime.sandbox.SandboxCommandRuntime
import ru.souz.runtime.sandbox.SandboxScope
import ru.souz.tool.BadInputException
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalSandboxCommandExecutorTest {
    @TempDir
    lateinit var tempRoot: Path

    @Test
    fun `rejects working directory outside sandbox`() = runTest {
        val home = createTempDirectory("sandbox-home-")
        val outside = createTempDirectory("sandbox-outside-")
        val sandbox = createSandbox(home)

        val error = assertFailsWith<BadInputException> {
            sandbox.commandExecutor.execute(
                SandboxCommandRequest(
                    runtime = SandboxCommandRuntime.BASH,
                    script = "pwd",
                    workingDirectory = outside.toString(),
                ),
            )
        }

        assertContains(error.message.orEmpty(), "Forbidden directory")
    }

    @Test
    fun `executes script path with args and stdin in resolved sandbox working directory`() = runTest {
        val home = createTempDirectory("sandbox-home-")
        val scripts = home.resolve("scripts").createDirectories()
        val script = scripts.resolve("echo arguments.sh").apply {
            // Git bash on Windows prints MSYS paths, so the working directory is checked through a file it creates.
            writeText($$"printf here > marker; printf '%s:%s:' \"$1\" \"$2\"; cat")
        }
        val sandbox = createSandbox(home)
        val input = "Привет\n".repeat(4_000)

        val result = sandbox.commandExecutor.execute(
            SandboxCommandRequest(
                runtime = SandboxCommandRuntime.BASH,
                scriptPath = script.toString(),
                args = listOf("first", "second"),
                workingDirectory = "~/scripts",
                stdin = input,
                // The OS directories only, as a Start-menu app on Windows has: `cat` must still be found.
                environment = mapOf("PATH" to if (isWindowsHost) "C:\\Windows\\System32;C:\\Windows" else "/usr/bin:/bin"),
            ),
        )

        assertEquals(0, result.exitCode, result.stderr)
        assertEquals("first:second:$input", result.stdout)
        assertEquals("here", Files.readString(scripts.resolve("marker")))
    }

    @Test
    fun `passes inline scripts and arguments with quotes and backslashes intact`() = runTest {
        val sandbox = createSandbox(createTempDirectory("sandbox-home-"))
        val arguments = listOf(
            "", "say \"hi\"", "a\\\\b\\", "{\"json\": [1, \"two\"]}", "Привет \"мир\"", "x".repeat(MSYS_ARGUMENT_LIMIT),
        )

        for (runtime in listOf(SandboxCommandRuntime.BASH, SandboxCommandRuntime.PYTHON)) {
            val result = sandbox.commandExecutor.execute(
                SandboxCommandRequest(
                    runtime = runtime,
                    script = if (runtime == SandboxCommandRuntime.BASH) {
                        $$"printf '%s|' \"$@\""
                    } else {
                        "import sys; sys.stdout.buffer.write('|'.join(sys.argv[1:]).encode() + b'|')"
                    },
                    args = arguments,
                ),
            )

            assertEquals(0, result.exitCode, "$runtime: ${result.stderr}")
            assertEquals(arguments.joinToString("|", postfix = "|"), result.stdout, "$runtime")
        }

        if (isWindowsHost) {
            val tooLong = SandboxCommandRequest(
                runtime = SandboxCommandRuntime.BASH,
                script = "true",
                args = listOf("x".repeat(MSYS_ARGUMENT_LIMIT + 1)),
            )
            val error = assertFailsWith<IllegalArgumentException> { sandbox.commandExecutor.execute(tooLong) }
            assertContains(error.message.orEmpty(), "Git bash on Windows cuts")
        }
    }

    @Test
    fun `finds Git for Windows bash next to git on PATH or in the default install folder`() {
        val programFiles = createTempDirectory("program-files-")
        val gitCmd = programFiles.resolve("Git/cmd").createDirectories().apply { resolve("git.exe").writeText("") }
        val bash = programFiles.resolve("Git/usr/bin").createDirectories().resolve("bash.exe").apply { writeText("") }

        assertEquals(bash.toString(), gitBash(path = gitCmd.toString(), programFiles = null, localAppData = null))
        assertEquals(bash.toString(), gitBash(path = "", programFiles = programFiles.toString(), localAppData = null))
        val portable = tempRoot.resolve("app resources/git")
        val bundled = portable.resolve("usr/bin").createDirectories().resolve("bash.exe").apply { writeText("") }
        assertEquals(
            bundled.toString(),
            gitBash(path = gitCmd.toString(), programFiles = null, localAppData = null, portableGit = portable),
        )
        val missing = assertFailsWith<IllegalStateException> { gitBash(path = "", programFiles = null, localAppData = null) }
        assertContains(missing.message.orEmpty(), "install it from https://git-scm.com/download/win")
    }

    @Test
    fun `truncates noisy stdout and stderr`() = runTest {
        val home = createTempDirectory("sandbox-home-")
        val sandbox = createSandbox(home)

        val result = sandbox.commandExecutor.execute(
            SandboxCommandRequest(
                runtime = SandboxCommandRuntime.BASH,
                script = "printf '%66000s' o; printf '%66000s' e >&2",
                timeoutMillis = 30_000,
            )
        )

        assertEquals(0, result.exitCode)
        assertContains(result.stdout, SANDBOX_COMMAND_OUTPUT_TRUNCATION_PREFIX)
        assertContains(result.stderr, SANDBOX_COMMAND_OUTPUT_TRUNCATION_PREFIX)
        assertTrue(result.stdout.length < SANDBOX_COMMAND_OUTPUT_LIMIT_BYTES + 100)
        assertTrue(result.stderr.length < SANDBOX_COMMAND_OUTPUT_LIMIT_BYTES + 100)
    }

    @Test
    fun `does not hang when background child retains stdin and stdout`() = runBlocking {
        val home = createTempDirectory("sandbox-home-")
        val sandbox = createSandbox(home)
        val pidFile = home.resolve("child-pid")
        val startedAt = System.nanoTime()
        try {
            val result = sandbox.commandExecutor.execute(SandboxCommandRequest(
                runtime = SandboxCommandRuntime.PYTHON,
                script = """
                    import pathlib, subprocess, sys
                    child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(5)'],
                                             stdin=sys.stdin, stdout=sys.stdout, stderr=sys.stderr)
                    pathlib.Path('child-pid').write_text(str(child.pid))
                    print('done', end='', flush=True)
                """.trimIndent(),
                workingDirectory = home.toString(),
                timeoutMillis = if (isWindowsHost) 2_000 else 500,
                stdin = "x".repeat(90_000),
            ))

            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
            assertEquals(0, result.exitCode)
            assertEquals("done", result.stdout)
            assertTrue(elapsedMillis < 3_000, "Inherited streams delayed completion: ${elapsedMillis}ms")
            // Windows hosts terminate the descendant, so its output readers must not outlive the command.
            // POSIX hosts no longer see the orphaned descendant; its readers end when it exits.
            if (System.getProperty("os.name").startsWith("Windows")) {
                withTimeout(2_000) {
                    while (Thread.getAllStackTraces().keys.any { it.name.startsWith("local-sandbox-command-") }) delay(10)
                }
            }
        } finally {
            if (Files.exists(pidFile)) {
                ProcessHandle.of(Files.readString(pidFile).toLong()).ifPresent { it.destroyForcibly() }
            }
        }
    }

    @Test
    fun `timeout and cancellation terminate the process and its children`() = runBlocking {
        for (cancel in listOf(false, true)) for (input in listOf(null, "x".repeat(90_000))) {
            val home = createTempDirectory("sandbox-home-")
            val sandbox = createSandbox(home)
            val pidFile = home.resolve("pids")
            var phase = "waiting for PID file"
            var pids = emptyList<Long>()
            var commandResult: SandboxCommandResult? = null
            try {
                withTimeout(10_000) {
                    val execution = async {
                        sandbox.commandExecutor.execute(SandboxCommandRequest(
                            runtime = SandboxCommandRuntime.PROCESS,
                            command = listOf(bash, "--noprofile", "--norc", "-c",
                                $$"$$HOST_PIDS sleep 30 & host_pids $$ $!; printf '%s %s' $REPLY > pids.tmp; mv pids.tmp pids; wait"),
                            environment = mapOf("BASH_ENV" to "/dev/null"),
                            workingDirectory = home.toString(),
                            timeoutMillis = if (cancel) null else if (isWindowsHost) 3_000 else 1_000,
                            stdin = input,
                        )).also { commandResult = it }
                    }
                    // Cancel only after both PIDs are published; allow startup and draining in the test watchdog.
                    pids = awaitPublishedPids(pidFile, execution)
                    phase = if (cancel) "cancelling command" else "waiting for command timeout"
                    if (cancel) {
                        assertTrue(execution.isActive)
                        assertTrue(pids.all(::isProcessRunning))
                        execution.cancelAndJoin()
                        assertTrue(execution.isCancelled)
                    } else {
                        val result = execution.await()
                        assertEquals(-1, result.exitCode)
                        assertTrue(result.timedOut)
                    }
                    phase = "waiting for process termination"
                    while (pids.any(::isProcessRunning)) delay(10)
                }
                phase = "completed"
            } finally {
                if (phase != "completed") {
                    System.err.println(
                        "Process cleanup failed: cancel=$cancel, stdinBytes=${input?.length ?: 0}, phase=$phase, " +
                            "pidFileExists=${Files.exists(pidFile)}, result=$commandResult, " +
                            "running=${pids.associateWith(::isProcessRunning)}",
                    )
                }
            }
        }
    }

    @Test
    fun `terminates the parent before children can resume its startup script`() = runBlocking {
        val home = createTempDirectory("sandbox-startup-")
        val sandbox = createSandbox(home)
        val pidFile = home.resolve("startup-pids")
        val continuedFile = home.resolve("continued")
        val startup = home.resolve("startup.sh").apply {
            writeText($$"""
                $$HOST_PIDS
                sleep 30 &
                first="$!"
                pids="$$ $first"
                for i in {1..63}; do
                    sleep 30 &
                    pids="$pids $!"
                done
                host_pids $pids
                printf '%s' "$REPLY" > startup-pids.tmp
                mv startup-pids.tmp startup-pids
                wait "$first"
            """.trimIndent())
        }
        var pids = emptyList<Long>()
        try {
            withTimeout(20_000) {
                val request = SandboxCommandRequest(
                    runtime = SandboxCommandRuntime.PROCESS,
                    command = listOf(bash, "--noprofile", "--norc", "-c", "printf continued > continued"),
                    workingDirectory = home.toString(),
                    environment = mapOf("BASH_ENV" to startup.toString()),
                )
                val execution = async { sandbox.commandExecutor.execute(request) }
                pids = awaitPublishedPids(pidFile, execution)
                assertEquals(65, pids.size)
                assertTrue(execution.isActive)
                execution.cancelAndJoin()
                assertFalse(Files.exists(continuedFile), "Killing a child resumed the parent after cancellation")
                while (pids.any(::isProcessRunning)) delay(10)
            }
        } finally {
            if (pids.isEmpty() && Files.exists(pidFile)) {
                pids = Files.readString(pidFile).split(' ').map(String::toLong)
            }
            pids.filter(::isProcessRunning).forEach { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
        }
    }

    private val bash = if (isWindowsHost) gitBash() else "bash"

    private suspend fun awaitPublishedPids(path: Path, execution: Deferred<SandboxCommandResult>): List<Long> {
        while (execution.isActive && !Files.exists(path)) delay(10)
        if (!Files.exists(path)) error("Command ended before publishing process IDs: ${execution.await()}")
        return Files.readString(path).split(' ').map(String::toLong)
    }

    private fun isProcessRunning(pid: Long): Boolean {
        if (!ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) return false
        // Linux retains killed children as zombies until their new parent reaps them.
        val state = try {
            Files.readString(Path.of("/proc/$pid/stat")).substringAfterLast(") ").first()
        } catch (_: IOException) {
            null
        }
        return state != 'Z'
    }

    private companion object {
        /**
         * `host_pids ID...` sets REPLY to the host process IDs. Git bash on Windows reports MSYS IDs and keeps the host
         * ones in /proc; a program started in the background gets a new host process under the same MSYS ID shortly
         * after the forked shell. Wait for sleep to replace that shell before reading its host PID.
         */
        const val HOST_PIDS = $$"""
            host_pids() {
                REPLY=$*
                [ -r /proc/$1/winpid ] || return 0
                REPLY=
                for p; do
                    while [[ $p != $$ && $(</proc/$p/exename) != */sleep ]]; do sleep 0.01; done
                    REPLY=$REPLY${REPLY:+ }$(</proc/$p/winpid)
                done
            }
        """
    }

    private fun createSandbox(home: Path) = LocalRuntimeSandbox(
        scope = SandboxScope(userId = "user-1"),
        settingsProvider = mockk<SettingsProvider> { every { forbiddenFolders } returns emptyList() },
        homePath = home,
        stateRoot = createTempDirectory("sandbox-state-"),
    )

    private fun createTempDirectory(prefix: String): Path =
        Files.createTempDirectory(tempRoot, prefix)
}
