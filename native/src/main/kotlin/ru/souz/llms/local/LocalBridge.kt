package ru.souz.llms.local

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory
import ru.souz.paths.DefaultSouzPaths
import ru.souz.paths.SouzPaths

// The bridge exchanges UTF-8 JSON even when JNA defaults to a Windows code page.
private const val BRIDGE_ENCODING = "UTF-8"

internal interface SouzLlamaBridgeLibrary : Library {
    fun souz_llama_healthcheck(): Pointer?
    fun souz_llama_runtime_create(configJson: String?, errorBuffer: ByteArray, errorBufferSize: Long): Pointer?
    fun souz_llama_runtime_destroy(runtime: Pointer?)
    fun souz_llama_model_load(runtime: Pointer, requestJson: String, errorBuffer: ByteArray, errorBufferSize: Long): Pointer?
    fun souz_llama_model_unload(runtime: Pointer, model: Pointer?)
    fun souz_llama_generate(runtime: Pointer, model: Pointer, requestJson: String, errorBuffer: ByteArray, errorBufferSize: Long): Pointer?
    fun souz_llama_embeddings(runtime: Pointer, model: Pointer, requestJson: String, errorBuffer: ByteArray, errorBufferSize: Long): Pointer?
    fun souz_llama_generate_stream(
        runtime: Pointer,
        model: Pointer,
        requestJson: String,
        callback: StreamCallback?,
        userData: Pointer?,
        errorBuffer: ByteArray,
        errorBufferSize: Long,
    ): Pointer?

    fun souz_llama_cancel(runtime: Pointer)
    fun souz_llama_string_free(value: Pointer?)

    fun interface StreamCallback : Callback {
        fun invoke(eventJson: Pointer?, userData: Pointer?)
    }
}

private fun SouzLlamaBridgeLibrary.consumeString(pointer: Pointer): String = try {
    pointer.getString(0, BRIDGE_ENCODING)
} finally {
    souz_llama_string_free(pointer)
}

internal interface PosixCLibrary : Library {
    fun setenv(name: String, value: String, overwrite: Int): Int
}

class LocalBridgeLoader(
    private val hostInfoProvider: LocalHostInfoProvider,
    private val paths: SouzPaths = DefaultSouzPaths(),
) {
    private val l = LoggerFactory.getLogger(LocalBridgeLoader::class.java)

    private val cached = AtomicReference<LoadedBridge?>(null)

    fun healthcheck(): String {
        val library = loadLibrary()
        val pointer = library.souz_llama_healthcheck()
            ?: error("Bridge healthcheck returned an empty response.")
        return library.consumeString(pointer)
    }

    internal fun library(): SouzLlamaBridgeLibrary = loadLibrary()

    private fun loadLibrary(): SouzLlamaBridgeLibrary {
        val host = hostInfoProvider.current()
        val platform = host.platform
            ?: error("Unsupported platform for local inference: ${host.osName} (${host.osArch})")

        cached.get()?.takeIf { it.platform == platform }?.let { return it.library }

        synchronized(this) {
            cached.get()?.takeIf { it.platform == platform }?.let { return it.library }
            val extracted = extractLibrary(platform)
            configureEnvironmentBeforeLoad(platform)
            l.info("Loading local bridge from {}", extracted)
            val library = Native.load(
                extracted.toAbsolutePath().toString(),
                SouzLlamaBridgeLibrary::class.java,
                mapOf(Library.OPTION_STRING_ENCODING to BRIDGE_ENCODING),
            )
            cached.set(LoadedBridge(platform = platform, path = extracted, library = library))
            return library
        }
    }

    private fun extractLibrary(platform: LocalPlatform): Path {
        val resourcePath = "${platform.resourceDirectory}/${platform.libraryFileName}"
        val resourceStream = javaClass.classLoader.getResourceAsStream(resourcePath)
            ?: error("Local bridge resource not found: $resourcePath")

        val targetDir = paths.nativeLibsDir.resolve(platform.resourceDirectory)
        if (platform == LocalPlatform.WINDOWS_X64) {
            return resourceStream.use { extractWindowsLibrary(targetDir, platform.libraryFileName, it.readBytes()) }
        }
        Files.createDirectories(targetDir)
        val target = targetDir.resolve(platform.libraryFileName)
        resourceStream.use { input ->
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
        }
        target.toFile().setExecutable(true)
        return target
    }

    private fun extractWindowsLibrary(root: Path, fileName: String, bytes: ByteArray): Path {
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val versionDirectory = Files.createDirectories(root.resolve(digest))
        val target = versionDirectory.resolve(fileName)
        if (Files.isRegularFile(target)) return target

        // Windows keeps a loaded DLL locked. Publish a new filename for each binary revision.
        val temporary = Files.createTempFile(versionDirectory, ".bridge-", ".tmp")
        try {
            Files.write(temporary, bytes)
            try {
                Files.move(temporary, target)
            } catch (alreadyPublished: FileAlreadyExistsException) {
                if (!Files.isRegularFile(target)) throw alreadyPublished
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
        return target
    }

    private fun configureEnvironmentBeforeLoad(platform: LocalPlatform) {
        if (platform != LocalPlatform.MACOS_ARM64 && platform != LocalPlatform.MACOS_X64) {
            return
        }
        val keepResidency = System.getenv("SOUZ_LLAMA_METAL_RESIDENCY")
            ?.let { value -> value.equals("1", ignoreCase = true) || value.equals("true", ignoreCase = true) }
            ?: false
        if (keepResidency) {
            return
        }

        val libc = Native.load("c", PosixCLibrary::class.java)
        libc.setenv("GGML_METAL_NO_RESIDENCY", "1", 1)
    }

    private data class LoadedBridge(
        val platform: LocalPlatform,
        val path: Path,
        val library: SouzLlamaBridgeLibrary,
    )
}

class LocalNativeBridge(
    private val loader: LocalBridgeLoader,
) {
    fun healthcheck(): String = loader.healthcheck()

    fun createRuntime(): Pointer {
        val errorBuffer = ByteArray(ERROR_BUFFER_SIZE)
        val runtime = loader.library().souz_llama_runtime_create("{}", errorBuffer, errorBuffer.size.toLong())
        return runtime ?: error(errorMessage("Failed to create local runtime", errorBuffer))
    }

    fun destroyRuntime(runtime: Pointer?) {
        loader.library().souz_llama_runtime_destroy(runtime)
    }

    fun loadModel(runtime: Pointer, requestJson: String): Pointer {
        val errorBuffer = ByteArray(ERROR_BUFFER_SIZE)
        val model = loader.library().souz_llama_model_load(runtime, requestJson, errorBuffer, errorBuffer.size.toLong())
        return model ?: error(errorMessage("Failed to load local model", errorBuffer))
    }

    fun unloadModel(runtime: Pointer, model: Pointer?) {
        loader.library().souz_llama_model_unload(runtime, model)
    }

    fun generate(runtime: Pointer, model: Pointer, requestJson: String): String {
        val errorBuffer = ByteArray(ERROR_BUFFER_SIZE)
        val library = loader.library()
        val pointer = library.souz_llama_generate(runtime, model, requestJson, errorBuffer, errorBuffer.size.toLong())
            ?: error(errorMessage("Local generation failed", errorBuffer))
        return library.consumeString(pointer)
    }

    fun embeddings(runtime: Pointer, model: Pointer, requestJson: String): String {
        val errorBuffer = ByteArray(ERROR_BUFFER_SIZE)
        val library = loader.library()
        val pointer = library.souz_llama_embeddings(runtime, model, requestJson, errorBuffer, errorBuffer.size.toLong())
            ?: error(errorMessage("Local embeddings failed", errorBuffer))
        return library.consumeString(pointer)
    }

    fun generateStream(
        runtime: Pointer,
        model: Pointer,
        requestJson: String,
        onEvent: (String) -> Unit,
    ): String {
        val errorBuffer = ByteArray(ERROR_BUFFER_SIZE)
        val callback = SouzLlamaBridgeLibrary.StreamCallback { eventJson, _ ->
            val eventText = eventJson?.getString(0, BRIDGE_ENCODING) ?: return@StreamCallback
            onEvent(eventText)
        }
        val library = loader.library()
        val pointer = library.souz_llama_generate_stream(
            runtime = runtime,
            model = model,
            requestJson = requestJson,
            callback = callback,
            userData = null,
            errorBuffer = errorBuffer,
            errorBufferSize = errorBuffer.size.toLong(),
        ) ?: error(errorMessage("Local streaming generation failed", errorBuffer))
        return library.consumeString(pointer)
    }

    fun cancel(runtime: Pointer) {
        loader.library().souz_llama_cancel(runtime)
    }

    private fun errorMessage(prefix: String, buffer: ByteArray): String {
        val details = buffer.decodeToString().trimEnd('\u0000').ifBlank { "unknown error" }
        return "$prefix: $details"
    }

    private companion object {
        const val ERROR_BUFFER_SIZE = 16 * 1024
    }
}
