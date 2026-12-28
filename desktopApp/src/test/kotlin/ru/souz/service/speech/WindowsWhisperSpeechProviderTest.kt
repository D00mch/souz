package ru.souz.service.speech

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.souz.llms.local.LocalModelStore
import java.nio.file.Files
import java.nio.file.Path
import javax.sound.sampled.AudioSystem
import kotlin.test.assertContains
import kotlin.test.assertFalse

@EnabledOnOs(OS.WINDOWS)
@EnabledIfEnvironmentVariable(named = "SOUZ_TEST_WHISPER_FIXTURES", matches = ".+")
class WindowsWhisperSpeechProviderTest {
    @Test
    @Timeout(60)
    fun `recognizes recorded WAV and ambient PCM with the bundled executable`(@TempDir temp: Path) = runBlocking {
        val root = temp.resolve("Speech fixture \u0420\u0443")
        var selected = SpeechRecognitionLanguage.EN
        val recognizer = recognizer(root) { selected }
        val english = recognizer.recognize(audio("en")).lowercase()
        assertContains(english, "windows runs offline")
        selected = SpeechRecognitionLanguage.RU
        val russian = recognizer.recognize(pcm("ru")).lowercase()
        assertContains(russian, "\u0431\u0435\u0437 \u0438\u043d\u0442\u0435\u0440\u043d\u0435\u0442\u0430")
        assertContains(russian, "\u043d\u0430 \u0440\u0443\u0441\u0441\u043a\u043e\u043c \u044f\u0437\u044b\u043a\u0435")
        assertNoTemporaryRecordings(root)
    }

    @Test
    @Timeout(60)
    fun `cancels the native process and accepts a subsequent recording`(@TempDir temp: Path) = runBlocking {
        val recognizer = recognizer(temp) { SpeechRecognitionLanguage.EN }
        val job = launch {
            recognizer.recognize(pcm("cancel").copyOf(16_000 * 2 * 40))
        }
        val process = withTimeout(10_000) {
            var running = recognizerProcess(temp)
            while (running == null) {
                delay(10)
                running = recognizerProcess(temp)
            }
            running
        }
        job.cancelAndJoin()
        assertFalse(process.isAlive)
        assertNoTemporaryRecordings(temp)
        assertContains(recognizer.recognize(audio("en")).lowercase(), "windows runs offline")
    }

    private fun recognizer(root: Path, language: SpeechRecognitionLanguageProvider): WindowsWhisperSpeechProvider {
        val store = LocalModelStore(root.resolve("models"))
        val target = store.modelPath(WindowsWhisperModel)
        Files.createDirectories(target.parent)
        Files.copy(fixtures.resolve(target.fileName), target)
        return WindowsWhisperSpeechProvider(store, root, language)
    }

    private fun assertNoTemporaryRecordings(root: Path) {
        val directory = LocalModelStore(root.resolve("models")).modelPath(WindowsWhisperModel).parent
        Files.list(directory).use { files ->
            assertFalse(files.anyMatch { it.fileName.toString().startsWith("speech-") })
        }
    }

    private fun recognizerProcess(root: Path): ProcessHandle? = ProcessHandle.current().descendants().use { processes ->
        processes.filter { it.info().command().orElse("").startsWith(root.resolve("native").toString(), ignoreCase = true) }
            .findFirst().orElse(null)
    }

    private fun audio(name: String) = Files.readAllBytes(fixtures.resolve("$name.wav"))

    private fun pcm(name: String) = AudioSystem.getAudioInputStream(fixtures.resolve("$name.wav").toFile())
        .use { it.readAllBytes() }

    private val fixtures = Path.of(System.getenv("SOUZ_TEST_WHISPER_FIXTURES"))
}
