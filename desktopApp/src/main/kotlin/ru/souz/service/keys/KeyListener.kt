package ru.souz.service.keys

import com.github.kwhat.jnativehook.GlobalScreen
import com.github.kwhat.jnativehook.NativeHookException
import com.github.kwhat.jnativehook.NativeInputEvent
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent
import com.github.kwhat.jnativehook.keyboard.NativeKeyListener
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.milliseconds

internal class HotkeyListener(
    private val onPressed: (Boolean) -> Unit,
    private val onDoubleClick: () -> Unit,
    private val windows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : NativeKeyListener, AutoCloseable {
    private var spaceDown = false
    private var pendingHold: Job? = null
    private var active = false
    private var lastTap: TimeMark? = null
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    @Synchronized
    override fun nativeKeyPressed(event: NativeKeyEvent) {
        if (!matchesPress(event) || pendingHold != null || active) return
        pendingHold = scope.launch {
            delay(HOLD_THRESHOLD)
            activate(this.coroutineContext[Job])
        }
    }

    @Synchronized
    private fun activate(job: Job?) {
        if (pendingHold !== job || job == null) return
        pendingHold = null
        active = true
        lastTap = null
        onPressed(true)
    }

    @Synchronized
    override fun nativeKeyReleased(event: NativeKeyEvent) {
        if (!matchesRelease(event)) return
        if (active) {
            active = false
            onPressed(false)
        } else {
            val hold = pendingHold ?: return
            pendingHold = null
            hold.cancel()
            if (lastTap?.elapsedNow()?.let { it < DOUBLE_TAP_THRESHOLD } == true) {
                lastTap = null
                onDoubleClick()
            } else {
                lastTap = TimeSource.Monotonic.markNow()
            }
        }
    }

    private fun matchesPress(event: NativeKeyEvent): Boolean {
        if (!windows) return event.rawCode == OPTION_RAW_CODE && event.keyCode == VK.SHIFT
        if (event.keyCode != NativeKeyEvent.VC_SPACE || spaceDown) return false
        spaceDown = true
        val modifiers = event.modifiers
        return modifiers and NativeInputEvent.CTRL_MASK != 0 &&
            modifiers and NativeInputEvent.ALT_L_MASK != 0 &&
            modifiers and (NativeInputEvent.SHIFT_MASK or NativeInputEvent.META_MASK or NativeInputEvent.ALT_R_MASK) == 0
    }

    private fun matchesRelease(event: NativeKeyEvent): Boolean {
        if (!windows) return event.rawCode == OPTION_RAW_CODE && event.keyCode == VK.SHIFT
        return when (event.keyCode) {
            NativeKeyEvent.VC_SPACE -> {
                spaceDown = false
                true
            }
            NativeKeyEvent.VC_ALT -> event.keyLocation != NativeKeyEvent.KEY_LOCATION_RIGHT
            NativeKeyEvent.VC_CONTROL -> true
            else -> false
        }
    }

    @Synchronized
    override fun close() {
        pendingHold = null
        active = false
        lastTap = null
        scope.cancel()
    }

    private companion object {
        const val OPTION_RAW_CODE = 61
        val HOLD_THRESHOLD = 200.milliseconds
        val DOUBLE_TAP_THRESHOLD = 700.milliseconds
    }
}

fun main() {
    val l = LoggerFactory.getLogger("HotkeyListener")
    val hotkeyListener = HotkeyListener(
        onPressed = { pressed ->
            val msg = if (pressed) {
                "onStart"
            } else {
                "onStop"
            }
            l.info(msg)
        },
        onDoubleClick = { l.info("double click") },
    )

    try {
        GlobalScreen.registerNativeHook()
        GlobalScreen.addNativeKeyListener(hotkeyListener)
    } catch (e: NativeHookException) {
        l.error("Failed to register native hook: ${e.message}")
        exitProcess(1)
    }

    Thread.currentThread().join()
}
