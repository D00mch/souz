package ru.souz.tool.browser

import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import ru.souz.service.keys.HotKey
import ru.souz.service.keys.prepareWindowsShortcut
import java.awt.event.KeyEvent
import java.nio.file.Path

internal fun pressWindowsBrowserHotkey(hotKey: HotKey) {
    val user = User32.INSTANCE
    prepareWindowsShortcut(windowsBrowserKeys(hotKey), user) { window ->
        val pid = IntByReference()
        user.GetWindowThreadProcessId(window, pid)
        if (pid.value == 0) return@prepareWindowsShortcut false
        val process = ProcessHandle.of(Integer.toUnsignedLong(pid.value)).orElse(null)
        val executable = process?.info()?.command()?.orElse(null)?.let { Path.of(it).fileName.toString() }
        executable.equals("chrome.exe", ignoreCase = true) || executable.equals("msedge.exe", ignoreCase = true)
    }()
}

internal fun windowsBrowserKeys(hotKey: HotKey): List<Int> = when (hotKey) {
    HotKey.escape -> listOf(KeyEvent.VK_ESCAPE)
    HotKey.space, HotKey.scroll_down -> listOf(KeyEvent.VK_SPACE)
    HotKey.full_screen_toggle -> listOf(KeyEvent.VK_F11)
    HotKey.close_app -> listOf(WinUser.VK_MENU, KeyEvent.VK_F4)
    HotKey.cancel_last_action -> ctrl(KeyEvent.VK_Z)
    HotKey.copy -> ctrl(KeyEvent.VK_C)
    HotKey.paste -> ctrl(KeyEvent.VK_V)
    HotKey.find -> ctrl(KeyEvent.VK_F)
    HotKey.enter -> listOf(0x0D) // VK_RETURN
    HotKey.new_tab -> ctrl(KeyEvent.VK_T)
    HotKey.open_just_closed_tab -> listOf(WinUser.VK_CONTROL, WinUser.VK_SHIFT, KeyEvent.VK_T)
    HotKey.close_tab -> ctrl(KeyEvent.VK_W)
    HotKey.arrow_left -> listOf(KeyEvent.VK_LEFT)
    HotKey.arrow_right -> listOf(KeyEvent.VK_RIGHT)
    HotKey.arrow_up -> listOf(KeyEvent.VK_UP)
    HotKey.arrow_down -> listOf(KeyEvent.VK_DOWN)
    HotKey.page_up -> listOf(KeyEvent.VK_PAGE_UP)
    HotKey.page_down -> listOf(KeyEvent.VK_PAGE_DOWN)
}

private fun ctrl(key: Int) = listOf(WinUser.VK_CONTROL, key)
