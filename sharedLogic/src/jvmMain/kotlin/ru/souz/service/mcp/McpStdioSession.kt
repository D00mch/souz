package ru.souz.service.mcp

import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import ru.souz.llms.restJsonMapper
import ru.souz.runtime.sandbox.local.WindowsJob
import java.io.BufferedWriter
import java.io.EOFException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

private const val JSON_RPC_VERSION = "2.0"
private const val MCP_PROTOCOL_VERSION = "2025-06-18"

class McpStdioSession(
    private val config: McpServerConfig,
) : McpSession {
    private val l = LoggerFactory.getLogger(McpStdioSession::class.java)
    private val process: Process
    private val stdin: BufferedWriter
    // ioMutex allows one outstanding request. Keep unsolicited notifications out of the response slot.
    private val responses = Channel<JsonNode>(capacity = 1)
    private val windowsJob: WindowsJob?
    private val closed = AtomicBoolean()
    private val requestSeq = AtomicLong(1L)
    private val ioMutex = Mutex()
    private val initMutex = Mutex()
    private val timeoutMillis = config.timeoutMillis
    private val toolsApi = McpToolProtocolApi(
        initializeIfNeeded = { initializeIfNeeded() },
        request = { method, params -> request(method, params) },
    )

    private var initialized = false

    init {
        val builder = config.stdioProcessBuilder()
        windowsJob = WindowsJob.create()
        process = try {
            builder.start().also { windowsJob?.assign(it) }
        } catch (error: Exception) {
            windowsJob?.close()
            throw error
        }

        stdin = process.outputStream.bufferedWriter(Charsets.UTF_8)
        thread(name = "mcp-${config.name}-stdout", isDaemon = true) {
            val failure = runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    runBlocking {
                        while (true) {
                            val line = reader.readLine() ?: break
                            val node = runCatching { restJsonMapper.readTree(line) }
                                .onFailure { l.warn("Invalid MCP output from {}", config.name) }
                                .getOrNull() ?: continue
                            if (node.hasNonNull("id") && !node.has("method")) responses.send(node)
                        }
                    }
                }
            }.exceptionOrNull()
            responses.close(failure)
        }

        thread(
            name = "mcp-${config.name}-stderr",
            start = true,
            isDaemon = true,
        ) {
            process.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.isNotBlank()) l.debug("[mcp:{}] {}", config.name, line)
                }
            }
        }
    }

    suspend fun initializeIfNeeded() {
        initMutex.withLock {
            if (initialized) return
            request(
                method = "initialize",
                params = mapOf(
                    "protocolVersion" to MCP_PROTOCOL_VERSION,
                    "capabilities" to emptyMap<String, Any>(),
                    "clientInfo" to mapOf(
                        "name" to "souz",
                        "version" to "1.0.0",
                    ),
                ),
            )
            notify("notifications/initialized", emptyMap<String, Any>())
            initialized = true
        }
    }

    override suspend fun listTools(): List<McpRemoteTool> {
        return toolsApi.listTools()
    }

    override suspend fun callTool(
        toolName: String,
        arguments: Map<String, Any>,
    ): McpToolCallResult {
        return toolsApi.callTool(
            toolName = toolName,
            arguments = arguments,
        )
    }

    private suspend fun request(
        method: String,
        params: Any,
    ): JsonNode = ioMutex.withLock {
        ensureProcessAlive()
        val id = requestSeq.getAndIncrement()
        val message = linkedMapOf<String, Any>(
            "jsonrpc" to JSON_RPC_VERSION,
            "id" to id,
            "method" to method,
            "params" to params,
        )
        writeJson(message)
        readResponse(id)
    }

    private suspend fun notify(
        method: String,
        params: Any,
    ) = ioMutex.withLock {
        ensureProcessAlive()
        val message = linkedMapOf<String, Any>(
            "jsonrpc" to JSON_RPC_VERSION,
            "method" to method,
            "params" to params,
        )
        writeJson(message)
    }

    private suspend fun writeJson(payload: Any) {
        val line = restJsonMapper.writeValueAsString(payload)
        withContext(Dispatchers.IO) {
            stdin.write(line)
            stdin.newLine()
            stdin.flush()
        }
    }

    private suspend fun readResponse(requestId: Long): JsonNode = withTimeout(timeoutMillis) {
        lateinit var result: JsonNode
        while (true) {
            val response = responses.receiveCatching()
            val node = response.getOrNull() ?: throw (response.exceptionOrNull() ?: EOFException(
                "MCP server ${config.name} closed stdout while waiting for response to $requestId"
            ))
            if (node.path("id").asText() != requestId.toString()) continue

            val errorNode = node.path("error")
            if (!errorNode.isMissingNode && !errorNode.isNull) {
                val message = errorNode.path("message").asText(errorNode.toString())
                throw IllegalStateException("MCP request failed ($requestId): $message")
            }
            result = node.path("result")
            break
        }
        result
    }

    private fun ensureProcessAlive() {
        if (!process.isAlive) {
            throw IllegalStateException("MCP server ${config.name} is not running")
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        responses.cancel()
        val parent = process.toHandle()
        val children = parent.descendants().use { it.toList() }
        try {
            // Stop the process tree before closing pipes that may still be held by a child.
            windowsJob?.terminate()
            parent.destroy()
            children.forEach(ProcessHandle::destroy)
            process.waitFor(300, TimeUnit.MILLISECONDS)
        } finally {
            parent.destroyForcibly()
            children.filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly)
            windowsJob?.close()
            runCatching { stdin.close() }
        }
    }
}
