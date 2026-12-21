package ru.souz.service.audio

import com.sun.jna.platform.win32.COM.util.Factory
import com.sun.jna.platform.win32.COM.util.IDispatch
import com.sun.jna.platform.win32.COM.util.annotation.ComMethod
import com.sun.jna.platform.win32.COM.util.annotation.ComObject
import com.sun.jna.platform.win32.COM.util.annotation.ComProperty
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.souz.tool.config.ToolSoundConfig.Companion.DEFAULT_SPEED
import kotlin.math.roundToInt

internal object WindowsSpeech {
    private const val ASYNC = 1
    private const val PURGE = 2
    private const val PLAIN_TEXT = 16
    private const val POLL_MILLIS = 50

    suspend fun play(text: String, speed: Int) {
        currentCoroutineContext().ensureActive()
        withVoice(SapiVoice::class.java) { play(it, text, speed) }
    }

    inline fun <V : SapiVoice> withVoice(type: Class<V>, block: (V) -> Unit) {
        val factory = Factory()
        try {
            block(factory.createObject(type))
        } finally {
            try {
                factory.disposeAll()
            } finally {
                factory.comThread.terminate(1_000)
            }
        }
    }

    suspend fun play(voice: SapiVoice, text: String, speed: Int) {
        val context = currentCoroutineContext()
        context.ensureActive()
        voice.setRate(rateForSpeed(speed))
        context.ensureActive()
        try {
            voice.speak(text, ASYNC or PLAIN_TEXT)
            while (!voice.waitUntilDone(POLL_MILLIS)) context.ensureActive()
        } catch (error: Exception) {
            // SAPI can still be speaking after cancellation or a failed poll.
            runCatching { voice.speak("", ASYNC or PURGE or PLAIN_TEXT) }
                .onFailure { error.addSuppressed(it) }
            throw error
        }
    }

    // One 20-unit speed adjustment maps to one SAPI step around the system voice's normal rate.
    fun rateForSpeed(speed: Int): Int = ((speed.toDouble() - DEFAULT_SPEED) / 20).roundToInt().coerceIn(-10, 10)
}

@ComObject(progId = "SAPI.SpVoice")
internal interface SapiVoice : IDispatch {
    @ComProperty(name = "Rate")
    fun setRate(rate: Int)

    @ComMethod(name = "Speak")
    fun speak(text: String, flags: Int): Int

    @ComMethod(name = "WaitUntilDone")
    fun waitUntilDone(timeoutMillis: Int): Boolean
}
