package ru.souz.service.mcp

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import ru.souz.db.SettingsProvider
import ru.souz.llms.restJsonMapper
import ru.souz.runtime.sandbox.local.isWindowsHost
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectory
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class McpStdioSessionTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `batch commands preserve fixture arguments and release the process tree on refresh or shutdown`() = runBlocking {
        assumeTrue(isWindowsHost)
        val folder = temp.resolve("space in path").createDirectory()
        val source = folder.resolve("stdio server.py").apply { writeText(SERVER) }
        val python = ProcessBuilder("python", "-c", "import sys; print(sys.executable)").start()
        assertTrue(python.waitFor(5, TimeUnit.SECONDS))
        assertEquals(0, python.exitValue())
        val pythonPath = python.inputStream.bufferedReader().use { it.readText().trim() }
        val shim = folder.resolve("souz-mcp-fixture.cmd").apply {
            writeText("@echo off\r\n\"$pythonPath\" \"$source\" %*\r\n")
        }
        val fixtureArguments = listOf("with spaces", "", "&|<>^!", "%PATH%", "C:\\with spaces\\")
        var settings = ""
        val provider = mockk<SettingsProvider> {
            every { mcpServersJson } answers { settings }
            every { mcpServersFile } returns null
        }

        for ((index, executable) in listOf("souz-mcp-fixture", shim.toString()).withIndex()) {
            settings = restJsonMapper.writeValueAsString(
                mapOf("fixture" to mapOf(
                    "command" to executable,
                    "args" to fixtureArguments,
                    "cwd" to folder.toString(),
                    "env" to mapOf("Path" to "$folder;${System.getenv("PATH")}", "SOUZ_TEST_MARKER" to "fixture"),
                )),
            )
            McpClientManager(McpConfigProvider(provider)).use { manager ->
                val tool = withTimeout(8.seconds) { manager.tools().single() }
                val result = withTimeout(8.seconds) { manager.callTool(tool.fn.name, emptyMap()) }
                val observation = restJsonMapper.readTree(result.text)
                val processes = observation["pids"].map { ProcessHandle.of(it.asLong()).orElseThrow() }
                assertEquals(fixtureArguments, observation["args"].map { it.asText() })
                assertEquals(folder, Path.of(observation["cwd"].asText()))
                assertEquals("fixture", observation["marker"].asText())

                if (index == 0) {
                    settings = "{}"
                    assertTrue(withTimeout(3.seconds) { manager.refreshTools() }.isEmpty())
                } else {
                    manager.close()
                }
                for (process in processes) {
                    process.onExit().get(3, TimeUnit.SECONDS)
                    assertFalse(process.isAlive)
                }
            }
        }
    }

    @Test
    fun `stdio read deadline expires while the server still holds its output open`() = runBlocking {
        val python = if (isWindowsHost) "python" else "python3"
        val config = McpServerConfig(
            name = "slow",
            command = python,
            args = listOf("-c", "import time; time.sleep(4)"),
            timeoutMillis = 200,
        )

        McpStdioSession(config).use { session ->
            val start = TimeSource.Monotonic.markNow()
            assertFailsWith<TimeoutCancellationException> { session.listTools() }
            assertTrue(start.elapsedNow() < 3.seconds, "stdio response deadline waited for process exit")
        }
    }

    @Test
    fun `discovery skips a slow server and a timed out tool call is not replayed`() = runBlocking {
        val python = if (isWindowsHost) "python" else "python3"
        val server = temp.resolve("server.py").apply { writeText(SERVER) }
        val settings = restJsonMapper.writeValueAsString(
            mapOf(
                "slow" to mapOf(
                    "command" to python,
                    "args" to listOf("-c", "import time; time.sleep(4)"),
                    "timeoutMillis" to 1_000,
                ),
                "ready" to mapOf(
                    "command" to python, "args" to listOf(server.toString(), "stall"),
                    "cwd" to temp.toString(), "timeoutMillis" to 2_000,
                ),
            ),
        )
        val provider = mockk<SettingsProvider> {
            every { mcpServersJson } returns settings
        }
        McpClientManager(McpConfigProvider(provider)).use { manager ->
            val name = withTimeout(7.seconds) { manager.tools().single().fn.name }
            assertEquals("Mcp_ready_describe", name)
            assertFailsWith<TimeoutCancellationException> { manager.callTool(name, emptyMap()) }
            assertEquals(listOf("call"), temp.resolve("calls").readLines())
        }
    }

    private companion object {
        val SERVER = """
            import json, os, subprocess, sys
            for line in sys.stdin:
                request = json.loads(line)
                if "id" not in request:
                    continue
                method = request["method"]
                result = {}
                if method == "tools/list":
                    print(json.dumps({"jsonrpc": "2.0", "method": "notifications/tools/list_changed"}))
                    result = {"tools": [{"name": "describe", "inputSchema": {"type": "object"}}]}
                elif method == "tools/call":
                    if "stall" in sys.argv:
                        with open("calls", "a") as log:
                            print("call", file=log)
                        continue
                    child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(15)"])
                    observation = {"pids": [os.getpid(), child.pid], "args": sys.argv[1:],
                                   "cwd": os.getcwd(), "marker": os.environ["SOUZ_TEST_MARKER"]}
                    result = {"content": [{"type": "text", "text": json.dumps(observation)}]}
                print(json.dumps({"jsonrpc": "2.0", "id": request["id"], "result": result}), flush=True)
        """.trimIndent()
    }
}
