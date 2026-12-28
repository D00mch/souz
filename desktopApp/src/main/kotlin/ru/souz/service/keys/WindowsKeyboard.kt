package ru.souz.service.keys

import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.WORD
import com.sun.jna.platform.win32.WinUser
import ru.souz.tool.BadInputException
import java.awt.event.KeyEvent

private const val VK_LWIN = 0x5B
private const val VK_RWIN = 0x5C

internal fun prepareWindowsCtrlShortcut(key: Int, user32: User32 = User32.INSTANCE): () -> Unit =
    prepareWindowsShortcut(listOf(WinUser.VK_CONTROL, key), user32)

internal fun prepareWindowsShortcut(
    keys: List<Int>,
    user32: User32,
    isAllowed: (HWND) -> Boolean = { true },
): () -> Unit {
    val target = user32.GetForegroundWindow()
        ?.takeIf(isAllowed)
        ?: throw BadInputException("Focus the application where the shortcut should run.")
    val shortcutKeys = keys + listOf(WinUser.VK_CONTROL, WinUser.VK_SHIFT, WinUser.VK_MENU, VK_LWIN, VK_RWIN)
    return {
        if (shortcutKeys.any { user32.GetAsyncKeyState(it) < 0 }) {
            throw BadInputException("Release the shortcut keys and try again.")
        }
        sendWindowsShortcut(user32, target, keys)
    }
}

private fun sendWindowsShortcut(user32: User32, target: HWND, keys: List<Int>) {
    @Suppress("UNCHECKED_CAST")
    val inputs = WinUser.INPUT().toArray(keys.size * 2) as Array<WinUser.INPUT>
    val allKeys = keys + keys.asReversed()
    for ((index, input) in inputs.withIndex()) {
        val key = allKeys[index]
        input.type = DWORD(WinUser.INPUT.INPUT_KEYBOARD.toLong())
        input.input.setType(WinUser.KEYBDINPUT::class.java)
        input.input.ki.wVk = WORD(key.toLong())
        val keyUp = if (index >= keys.size) WinUser.KEYBDINPUT.KEYEVENTF_KEYUP else 0
        val extended = if (key in extendedKeys) WinUser.KEYBDINPUT.KEYEVENTF_EXTENDEDKEY else 0
        input.input.ki.dwFlags = DWORD((keyUp or extended).toLong())
    }

    if (user32.GetForegroundWindow() != target) {
        throw BadInputException("The active window changed. Focus the target application and try again.")
    }
    val size = inputs.first().size()
    val sent = user32.SendInput(DWORD(inputs.size.toLong()), inputs, size).toInt()
    if (sent == inputs.size) return

    // If Windows accepted key-down without the corresponding key-up, release those keys.
    val pendingReleases = minOf(sent, inputs.size - sent)
    if (pendingReleases > 0) {
        val releases = inputs.copyOfRange(inputs.size - pendingReleases, inputs.size)
        user32.SendInput(DWORD(pendingReleases.toLong()), releases, size)
    }
    throw BadInputException("Windows could not send the shortcut to the active application.")
}

private val extendedKeys = setOf(
    KeyEvent.VK_LEFT, KeyEvent.VK_RIGHT, KeyEvent.VK_UP, KeyEvent.VK_DOWN, KeyEvent.VK_PAGE_UP, KeyEvent.VK_PAGE_DOWN,
)
