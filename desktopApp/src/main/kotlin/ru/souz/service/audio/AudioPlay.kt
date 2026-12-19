@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)

package ru.souz.service.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import org.slf4j.LoggerFactory
import java.awt.Toolkit
import java.io.File
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.LineEvent
import ru.souz.db.ConfigStore
import ru.souz.tool.config.ToolSoundConfig
import ru.souz.tool.config.ToolSoundConfig.Companion.DEFAULT_SPEED
import ru.souz.ui.host.UiSpeechPlayer
import java.util.Random

private const val SPEED_KEY = ToolSoundConfig.SPEED_KEY

class Say : UiSpeechPlayer {
    private val log = LoggerFactory.getLogger(Say::class.java)
    private val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    private var sayProcess: Process? = null
    private val random = Random()

    private val jobs = ArrayList<Job>()
    private val _isSpeaking = MutableStateFlow(false)
    private val managingScope = CoroutineScope(SupervisorJob() + newSingleThreadContext("say-manage"))
    private val voiceScope = CoroutineScope(SupervisorJob() + newSingleThreadContext("say"))

    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    override fun queue(text: String, speed: Int?) {
        val effectiveSpeed = speed ?: ConfigStore.get(SPEED_KEY, DEFAULT_SPEED)
        managingScope.launch {
            val job = voiceScope.launch {
                if (windows) playWindowsText(text, effectiveSpeed) else playMacText(text, effectiveSpeed)
            }
            jobs.add(job)
            updateSpeakingState()
            job.invokeOnCompletion {
                managingScope.launch {
                    jobs.remove(job)
                    updateSpeakingState()
                }
            }
        }
    }

    fun queue(text: String) = queue(text, speed = null)

    fun queue(text: String, speed: Int) = queue(text, speed = speed as Int?)

    override fun clearQueue() {
        managingScope.launch {
            jobs.forEach { it.cancel() }
            jobs.clear()
            updateSpeakingState()
            stopSayProcess()
        }
    }

    private suspend fun playWindowsText(text: String, speed: Int) {
        try {
            WindowsSpeech.play(text, speed)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.warn("Windows speech playback failed", error)
        }
    }

    // Waiting on the dedicated voice thread keeps successive say processes from overlapping.
    private fun playMacText(text: String, speed: Int) {
        stopSayProcess()
        val saveEnding = "$text "
        sayProcess = ProcessBuilder("say", "-r", "$speed", "--", saveEnding).start()
        sayProcess?.waitFor()
    }

    private fun stopSayProcess() {
        sayProcess?.destroyForcibly()
        sayProcess = null
    }

    private fun updateSpeakingState() {
        managingScope.launch {
            _isSpeaking.value = jobs.isNotEmpty()
        }
    }

    override fun playTextRand(speed: Int, vararg texts: String) {
        val text = texts[random.nextInt(texts.size)]
        queue(text, speed)
    }

    fun playTextRand(vararg texts: String) = playTextRand(ConfigStore.get(SPEED_KEY, DEFAULT_SPEED), *texts)

    override fun playMacPing() = playCue("Tink")

    override fun playMacPingMsg() = playCue("Glass")

    private fun playCue(macSound: String) {
        if (windows) {
            Toolkit.getDefaultToolkit().beep()
            return
        }
        val clip = AudioSystem.getClip()
        clip.addLineListener { if (it.type == LineEvent.Type.STOP) clip.close() }
        AudioSystem.getAudioInputStream(File("/System/Library/Sounds/$macSound.aiff")).use { clip.open(it) }
        clip.start()
    }

    override fun chooseVoice() {
        if (windows) {
            // The modern Speech settings can select a different voice from SAPI.SpVoice.
            val system32 = File(checkNotNull(System.getenv("SystemRoot")), "System32")
            ProcessBuilder(
                system32.resolve("control.exe").path,
                system32.resolve("Speech/SpeechUX/sapi.cpl").path
            ).start()
            return
        }
        ProcessBuilder(
            "open",
            "x-apple.systempreferences:com.apple.preference.universalaccess?SpokenContent"
        ).start()
    }
}

fun main() {
    Say().playMacPing()
//    Say().playText("Можешь оценить скорость моей речи, она достаточно быстрая?")
}
