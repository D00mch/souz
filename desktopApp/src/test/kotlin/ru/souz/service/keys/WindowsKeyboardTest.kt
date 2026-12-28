package ru.souz.service.keys

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.souz.tool.BadInputException
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@EnabledOnOs(OS.WINDOWS)
class WindowsKeyboardTest {
    private val user32 = mockk<User32>()
    private val target = HWND(Pointer.createConstant(10))

    @Test
    fun sendsOneOrderedBatch() {
        every { user32.GetForegroundWindow() } returns target
        every { user32.GetAsyncKeyState(any()) } returns 0
        every { user32.SendInput(any(), any(), any()) } answers {
            val events = secondArg<Array<WinUser.INPUT>>().map { it.input.ki.wVk.toInt() to it.input.ki.dwFlags.toInt() }
            val keyUp = WinUser.KEYBDINPUT.KEYEVENTF_KEYUP
            assertEquals(listOf(WinUser.VK_CONTROL to 0, KeyEvent.VK_C to 0, KeyEvent.VK_C to keyUp, WinUser.VK_CONTROL to keyUp), events)
            DWORD(4)
        }

        prepareWindowsCtrlShortcut(KeyEvent.VK_C, user32)()
        verify(exactly = 1) { user32.SendInput(any(), any(), any()) }
    }

    @Test
    fun refusesToSendAfterFocusChanges() {
        every { user32.GetForegroundWindow() } returnsMany listOf(target, HWND(Pointer.createConstant(11)))
        every { user32.GetAsyncKeyState(any()) } returns 0

        val dispatch = prepareWindowsCtrlShortcut(KeyEvent.VK_V, user32)
        assertFailsWith<BadInputException> { dispatch() }
        verify(exactly = 0) { user32.SendInput(any(), any(), any()) }
    }

    @Test
    fun refusesToSendWhileModifierIsHeld() {
        every { user32.GetForegroundWindow() } returns target
        every { user32.GetAsyncKeyState(any()) } returns 0
        every { user32.GetAsyncKeyState(WinUser.VK_SHIFT) } returns Short.MIN_VALUE

        val dispatch = prepareWindowsCtrlShortcut(KeyEvent.VK_V, user32)
        assertFailsWith<BadInputException> { dispatch() }
        verify(exactly = 0) { user32.SendInput(any(), any(), any()) }
    }
}
