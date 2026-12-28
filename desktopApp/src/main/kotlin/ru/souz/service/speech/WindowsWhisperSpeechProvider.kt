package ru.souz.service.speech

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.souz.llms.local.LocalDownloadableProfile
import ru.souz.llms.local.LocalLicenseRequirements
import ru.souz.llms.local.LocalModelStore
import ru.souz.ui.host.WindowsSpeechModelHost
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal class WindowsWhisperSpeechProvider(
    private val models: LocalModelStore,
    private val stateRoot: Path,
    private val language: SpeechRecognitionLanguageProvider,
) : SpeechRecognitionProvider, WindowsSpeechModelHost {
    private val requests = Mutex()
    private val executableHash by lazy { LocalModelStore.sha256(bundledExecutable()) }
    @Volatile private var invalidModel = false

    override val enabled: Boolean
        get() = isInstalled()

    override val hasRequiredKey: Boolean
        get() = enabled

    override fun isInstalled(): Boolean {
        val path = models.modelPath(WindowsWhisperModel)
        return !invalidModel && Files.isRegularFile(path) && runCatching { Files.size(path) == MODEL_BYTES }.getOrDefault(false)
    }

    override suspend fun install() = requests.withLock {
        withContext(Dispatchers.IO) {
            val target = models.modelPath(WindowsWhisperModel)
            if (Files.isRegularFile(target) && !matchesModel(target)) Files.delete(target)
            models.download(WindowsWhisperModel)
            invalidModel = false
        }
    }

    override suspend fun recognize(audio: ByteArray): String = requests.withLock {
        withContext(Dispatchers.IO) {
            check(isInstalled()) { "Install the offline speech model in Settings → Models." }
            require(audio.size <= MAX_AUDIO_BYTES) { "Offline speech recognition supports up to 45 seconds per request." }
            if (audio.isEmpty()) return@withContext ""
            val model = models.modelPath(WindowsWhisperModel)
            if (!matchesModel(model)) {
                invalidModel = true
                error("The offline speech model failed verification. Reinstall it from Settings.")
            }

            val executable = extractExecutable()
            val work = Files.createTempDirectory(model.parent, "speech-")
            val input = work.resolve("audio.wav")
            val output = work.resolve("result.txt")
            try {
                Files.write(input, wav(audio))
                val command = listOf(
                    executable.toString(), "-m", "../${model.fileName}", "-f", "audio.wav",
                    "-l", language.current().apiCode,
                    "-t", Runtime.getRuntime().availableProcessors().coerceIn(1, 4).toString(),
                    "-ng", "-nt", "-np", "-otxt", "-of", "result",
                )
                runWhisper(command, work)
                if (!Files.isRegularFile(output)) error("The offline speech engine returned no transcript.")
                Files.readString(output).trim()
            } finally {
                deleteRecording(output, input, work)
            }
        }
    }

    // Windows may briefly retain file handles after the child process exits.
    private suspend fun deleteRecording(output: Path, input: Path, work: Path) = withContext(NonCancellable) {
        for (attempt in 0..4) {
            try {
                Files.deleteIfExists(output)
                Files.deleteIfExists(input)
                Files.deleteIfExists(work)
                break
            } catch (locked: FileSystemException) {
                if (attempt == 4) throw locked
                delay((25L shl attempt).milliseconds)
            }
        }
    }

    private suspend fun runWhisper(command: List<String>, workingDirectory: Path) = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(command)
            .directory(workingDirectory.toFile())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            process.outputStream.close()
            val completed = withTimeoutOrNull(120.seconds) { process.onExit().await() }
                ?: error("Offline speech recognition timed out.")
            check(completed.exitValue() == 0) { "The offline speech engine failed (exit ${completed.exitValue()})." }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (process.isAlive) {
                    process.destroyForcibly()
                    check(process.waitFor(5, TimeUnit.SECONDS)) { "The offline speech engine did not shut down." }
                }
            }
        }
    }

    private fun bundledExecutable() = requireNotNull(javaClass.getResourceAsStream(EXECUTABLE_RESOURCE)) {
        "The offline speech engine is missing from this Windows build."
    }

    private fun extractExecutable(): Path {
        val directory = stateRoot.resolve("native/whisper/$executableHash")
        Files.createDirectories(directory)
        val target = directory.resolve("whisper-cli.exe")
        if (Files.isRegularFile(target) && LocalModelStore.sha256(Files.newInputStream(target)) == executableHash) return target

        val temporary = Files.createTempFile(directory, "whisper-", ".tmp")
        try {
            bundledExecutable().use { Files.copy(it, temporary, StandardCopyOption.REPLACE_EXISTING) }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        return target
    }

    private fun wav(audio: ByteArray): ByteArray =
        if (audio.size >= 12 && audio.decodeToString(0, 4) == "RIFF" && audio.decodeToString(8, 12) == "WAVE") {
            audio
        } else {
            require(audio.size % 2 == 0) { "Audio must use complete 16-bit PCM samples." }
            pcm16MonoToWav(audio, 16_000, 1, 16)
        }

    private fun matchesModel(path: Path): Boolean =
        LocalModelStore.sha256(Files.newInputStream(path)) == WindowsWhisperModel.sha256

    companion object {
        private const val EXECUTABLE_RESOURCE = "/speech/windows-x64/whisper-cli.exe"
        private const val MODEL_BYTES = 59_707_625L
        private const val MAX_AUDIO_BYTES = 45 * 16_000 * 2 + 44

        fun isSupported(): Boolean {
            val architecture = System.getProperty("os.arch")
            return System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
                (architecture.equals("amd64", ignoreCase = true) || architecture.equals("x86_64", ignoreCase = true)) &&
                WindowsWhisperSpeechProvider::class.java.getResource(EXECUTABLE_RESOURCE) != null
        }
    }
}

internal object WindowsWhisperModel : LocalDownloadableProfile {
    override val id = "whisper-base"
    override val displayName = "Whisper Base"
    override val huggingFaceRepoId = "ggerganov/whisper.cpp"
    override val ggufFilename = "ggml-base-q5_1.bin"
    override val quantization = "Q5_1"
    override val minRamGb = 1
    override val licenseRequirements = LocalLicenseRequirements("MIT")
    override val defaultGpuLayers = 0
    override val sha256 = "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"
    override val downloadUrl =
        "https://huggingface.co/$huggingFaceRepoId/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/$ggufFilename?download=true"
}
