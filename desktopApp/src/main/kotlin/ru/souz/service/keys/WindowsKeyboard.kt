package ru.souz.service.keys

import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.platform.win32.WinDef.WORD
import com.sun.jna.platform.win32.WinUser
import ru.souz.tool.BadInputException

private const val VK_LWIN = 0x5B
private const val VK_RWIN = 0x5C

internal fun prepareWindowsCtrlShortcut(key: Int, user32: User32 = User32.INSTANCE): () -> Unit {
    val target = user32.GetForegroundWindow()
        ?: throw BadInputException("Focus the application where the shortcut should run.")
    val shortcutKeys = listOf(WinUser.VK_CONTROL, WinUser.VK_SHIFT, WinUser.VK_MENU, VK_LWIN, VK_RWIN, key)
    return {
        if (user32.GetForegroundWindow() != target) {
            throw BadInputException("The active window changed. Focus the target application and try again.")
        }
        if (shortcutKeys.any { user32.GetAsyncKeyState(it) < 0 }) {
            throw BadInputException("Release the shortcut keys and try again.")
        }
        sendWindowsCtrlShortcut(user32, key)
    }
}

private fun sendWindowsCtrlShortcut(user32: User32, key: Int) {
    @Suppress("UNCHECKED_CAST")
    val inputs = WinUser.INPUT().toArray(4) as Array<WinUser.INPUT>
    val keys = listOf(WinUser.VK_CONTROL, key, key, WinUser.VK_CONTROL)
    for ((index, input) in inputs.withIndex()) {
        input.type = DWORD(WinUser.INPUT.INPUT_KEYBOARD.toLong())
        input.input.setType(WinUser.KEYBDINPUT::class.java)
        input.input.ki.wVk = WORD(keys[index].toLong())
        input.input.ki.dwFlags = DWORD(if (index >= 2) WinUser.KEYBDINPUT.KEYEVENTF_KEYUP.toLong() else 0)
    }

    val size = inputs.first().size()
    val sent = user32.SendInput(DWORD(inputs.size.toLong()), inputs, size).toInt()
    if (sent == inputs.size) return

    // If Windows accepted key-down without the corresponding key-up, release those keys.
    when (sent) {
        1, 3 -> user32.SendInput(DWORD(1), arrayOf(inputs.last()), size)
        2 -> user32.SendInput(DWORD(2), inputs.copyOfRange(2, 4), size)
    }
    throw BadInputException("Windows could not send the shortcut to the active application.")
}
