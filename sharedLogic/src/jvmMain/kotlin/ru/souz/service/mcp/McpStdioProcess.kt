package ru.souz.service.mcp

import ru.souz.runtime.sandbox.local.isWindowsHost
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

internal fun McpServerConfig.stdioProcessBuilder(): ProcessBuilder {
    val executable = requireNotNull(command?.trim()?.takeIf(String::isNotEmpty)) {
        "MCP stdio server $name has empty command"
    }
    val builder = ProcessBuilder(listOf(executable) + args)
    cwd?.takeIf(String::isNotBlank)?.let { builder.directory(File(it)) }
    val environment = builder.environment()
    if (!isWindowsHost) {
        environment.putAll(env)
        return builder
    }

    for ((key, value) in env) {
        environment.keys.removeIf { it.equals(key, ignoreCase = true) }
        environment[key] = value
    }
    val resolved = resolveWindowsCommand(executable, builder)
    if (resolved != null) {
        val path = resolved.toString()
        builder.command(
            if (resolved.fileName.toString().substringAfterLast('.').lowercase() in batchExtensions) {
                windowsBatchCommand(path, args, environment)
            } else {
                listOf(path) + args
            },
        )
    }
    return builder
}

private val batchExtensions = setOf("bat", "cmd")
private val windowsExtensions = listOf(".com", ".exe", ".bat", ".cmd")

private fun resolveWindowsCommand(executable: String, builder: ProcessBuilder): Path? {
    val command = Path.of(executable.removeSurrounding("\""))
    val workingDirectory = builder.directory()?.toPath()?.toAbsolutePath() ?: Path.of("").toAbsolutePath()
    val hasExtension = '.' in command.fileName.toString()
    val environment = builder.environment()
    val extensions = environment.windowsValue("PATHEXT")
        ?.split(';')
        ?.map(String::lowercase)
        ?.filter { it in windowsExtensions }
        ?.ifEmpty { windowsExtensions } ?: windowsExtensions
    val directories = if (command.parent != null || command.root != null) {
        sequenceOf(workingDirectory)
    } else {
        environment.windowsValue("PATH").orEmpty().splitToSequence(';')
            .map { it.trim().removeSurrounding("\"") }
            .filter(String::isNotEmpty)
            .mapNotNull { runCatching { workingDirectory.resolve(it) }.getOrNull() }
    }
    val names = if (hasExtension) listOf(command) else extensions.map { Path.of("$command$it") }
    return directories.flatMap { dir -> names.asSequence().map(dir::resolve) }
        .firstOrNull(Files::isRegularFile)
}

private fun windowsBatchCommand(
    script: String,
    args: List<String>,
    environment: MutableMap<String, String>,
): List<String> {
    val systemRoot = checkNotNull(System.getenv("SystemRoot")) { "Windows SystemRoot is unavailable" }
    val cmd = Path.of(systemRoot, "System32", "cmd.exe").toString()
    val command = (listOf(script) + args).mapIndexed { index, value ->
        require(value.none { it == '"' || it == '\r' || it == '\n' || it == '\u0000' }) {
            "Windows batch MCP arguments cannot contain double quotes, newlines or NUL. Use a native executable for these arguments."
        }
        val argument = value + value.takeLastWhile { it == '\\' }
        val word = if ('%' in argument) {
            // CMD does not expand percent signs again inside a substituted value.
            var variable = "SOUZ_MCP_BATCH_$index"
            while (environment.windowsValue(variable) != null) variable += "_"
            environment[variable] = argument
            "%$variable%"
        } else {
            argument
        }
        "\"$word\""
    }.joinToString(" ")
    return listOf(cmd, "/d", "/v:off", "/s", "/c", "\"$command\"")
}

private fun Map<String, String>.windowsValue(key: String): String? =
    entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
