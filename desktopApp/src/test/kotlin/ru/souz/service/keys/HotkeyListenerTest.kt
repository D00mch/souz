package ru.souz.service.keys

import com.github.kwhat.jnativehook.NativeInputEvent
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent.NATIVE_KEY_PRESSED
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent.NATIVE_KEY_RELEASED
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent.VC_ALT
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent.VC_CONTROL
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent.VC_SPACE
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class HotkeyListenerTest {
    @Test
    fun `Windows hotkey needs Ctrl and left Alt and releases exactly once`() = runTest {
        val states = mutableListOf<Boolean>()
        HotkeyListener({ states += it }, {}, windows = true, dispatcher = StandardTestDispatcher(testScheduler)).use { listener ->
            listener.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VC_SPACE))
            advanceTimeBy(250)
            listener.nativeKeyReleased(key(NATIVE_KEY_RELEASED, VC_SPACE))
            listener.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VC_SPACE, NativeInputEvent.CTRL_L_MASK or NativeInputEvent.ALT_R_MASK))
            advanceTimeBy(250)
            listener.nativeKeyReleased(key(NATIVE_KEY_RELEASED, VC_SPACE))
            assertEquals(emptyList(), states)

            listener.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VC_SPACE, MODIFIERS))
            advanceTimeBy(199)
            assertEquals(emptyList(), states)
            advanceTimeBy(2)
            assertEquals(listOf(true), states)
            listener.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VC_SPACE, MODIFIERS))
            listener.nativeKeyReleased(key(NATIVE_KEY_RELEASED, VC_CONTROL))
            listener.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VC_SPACE, MODIFIERS))
            advanceTimeBy(250)
            assertEquals(listOf(true, false), states)
            listener.nativeKeyReleased(key(NATIVE_KEY_RELEASED, VC_SPACE))

            listener.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VC_SPACE, MODIFIERS))
            advanceTimeBy(201)
            listener.nativeKeyReleased(key(NATIVE_KEY_RELEASED, VC_ALT))
            assertEquals(listOf(true, false, true, false), states)
        }
    }

    @Test
    fun `double tap is separate from hold and unregister cancels pending activation`() = runTest {
        val states = mutableListOf<Boolean>()
        var taps = 0
        HotkeyListener({ states += it }, { taps++ }, windows = true, dispatcher = StandardTestDispatcher(testScheduler)).use { listener ->
            repeat(2) {
                listener.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VC_SPACE, MODIFIERS))
                listener.nativeKeyReleased(key(NATIVE_KEY_RELEASED, VC_SPACE))
            }
            listener.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VC_SPACE, MODIFIERS))
            runCurrent()
        }

        advanceTimeBy(250)
        assertEquals(1, taps)
        assertEquals(emptyList(), states)
    }

    @Test
    fun `macOS still uses the right Option event`() = runTest {
        val states = mutableListOf<Boolean>()
        HotkeyListener({ states += it }, {}, windows = false, dispatcher = StandardTestDispatcher(testScheduler)).use {
            it.nativeKeyPressed(key(NATIVE_KEY_PRESSED, VK.SHIFT, rawCode = 61))
            advanceTimeBy(201)
            it.nativeKeyReleased(key(NATIVE_KEY_RELEASED, VK.SHIFT, rawCode = 61))
            assertEquals(listOf(true, false), states)
        }
    }

    private fun key(id: Int, code: Int, modifiers: Int = 0, rawCode: Int = code) =
        NativeKeyEvent(id, modifiers, rawCode, code, NativeKeyEvent.CHAR_UNDEFINED)

    private companion object {
        const val MODIFIERS = NativeInputEvent.CTRL_L_MASK or NativeInputEvent.ALT_L_MASK
    }
}
