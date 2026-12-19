package ru.souz.service.audio

import com.sun.jna.platform.win32.COM.util.IDispatch
import com.sun.jna.platform.win32.COM.util.annotation.ComMethod
import com.sun.jna.platform.win32.COM.util.annotation.ComObject
import com.sun.jna.platform.win32.COM.util.annotation.ComProperty
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import ru.souz.tool.config.ToolSoundConfig.Companion.DEFAULT_SPEED
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WindowsSpeechTest {
    @Test
    fun `configured speeds map around the native default rate and clamp to SAPI limits`() {
        assertEquals(0, WindowsSpeech.rateForSpeed(DEFAULT_SPEED))
        assertEquals(-3, WindowsSpeech.rateForSpeed(DEFAULT_SPEED - 60))
        assertEquals(3, WindowsSpeech.rateForSpeed(DEFAULT_SPEED + 60))
        assertEquals(-10, WindowsSpeech.rateForSpeed(Int.MIN_VALUE))
        assertEquals(10, WindowsSpeech.rateForSpeed(Int.MAX_VALUE))
    }

    @Test
    fun `a failed playback poll purges speech and preserves the original error`() = runBlocking {
        val voice = mockk<SapiVoice>(relaxed = true)
        val failure = IllegalStateException("Polling failed")
        every { voice.waitUntilDone(any()) } throws failure

        assertSame(failure, assertFailsWith<IllegalStateException> {
            WindowsSpeech.play(voice, "Test", DEFAULT_SPEED)
        })
        val purgeBeforeSpeak = 2
        verify(exactly = 1) { voice.speak("", match { it and purgeBeforeSpeak != 0 }) }
    }

    @Test
    fun `native speech applies rate and purges the queue on cancellation`() = runBlocking {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        WindowsSpeech.withVoice(MutedVoice::class.java) { voice ->
            assumeTrue(voice.getAudioOutputs("", "").count > 0, "No SAPI audio output is installed.")
            voice.setVolume(0)
            withTimeout(7.seconds) {
                WindowsSpeech.play(voice, "Local speech output test.", speed = DEFAULT_SPEED + 60)
            }
            assertEquals(3, voice.getRate())

            val playback = launch(Dispatchers.IO) {
                WindowsSpeech.play(voice, "A local fixture for cancellation. ".repeat(30), DEFAULT_SPEED)
            }
            try {
                withTimeout(3.seconds) {
                    // WaitUntilDone(0) is true while idle. Cancel only once speech is active.
                    while (voice.waitUntilDone(0)) delay(20)
                }
            } finally {
                withTimeout(3.seconds) { playback.cancelAndJoin() }
            }
            assertTrue(voice.waitUntilDone(1_000))
        }
    }
}

@ComObject(progId = "SAPI.SpVoice")
internal interface MutedVoice : SapiVoice {
    @ComMethod(name = "GetAudioOutputs")
    fun getAudioOutputs(required: String, optional: String): SapiAudioOutputs

    @ComProperty(name = "Volume")
    fun setVolume(volume: Int)

    @ComProperty(name = "Rate")
    fun getRate(): Int
}

internal interface SapiAudioOutputs : IDispatch {
    @get:ComProperty(name = "Count")
    val count: Int
}
