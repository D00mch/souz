package ru.souz.tool.textReplace

import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** The OS clipboard is shared by every desktop agent and tool instance. */
internal object ClipboardTransactions {
    // This is a blocking JVM boundary. Reentrancy lets selection reads use GetClipboard.
    private val lock = ReentrantLock(true)

    fun <T> run(block: () -> T): T {
        lock.lockInterruptibly()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    fun <T> withTemporaryText(clipboard: Clipboard, text: String, block: () -> T): T {
        val previous = retryIfBusy { clipboard.getContents(null) } ?: EmptyClipboard
        var failure: Throwable? = null
        try {
            retryIfBusy { clipboard.setContents(StringSelection(text), null) }
            return block()
        } catch (cause: Throwable) {
            failure = cause
            throw cause
        } finally {
            try {
                retryIfBusy { clipboard.setContents(previous, null) }
            } catch (restoreFailure: Exception) {
                failure?.addSuppressed(restoreFailure) ?: throw restoreFailure
            }
        }
    }

    private fun <T> retryIfBusy(block: () -> T): T = try {
        block()
    } catch (_: IllegalStateException) {
        settle(20)
        block()
    }

    private object EmptyClipboard : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> = emptyArray()
        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = false
        override fun getTransferData(flavor: DataFlavor): Any = throw UnsupportedFlavorException(flavor)
    }

    /** Keep ownership while an already-dispatched native operation can still use the clipboard. */
    fun settle(delayMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs)
        var interrupted = false
        try {
            var remaining = deadline - System.nanoTime()
            while (remaining > 0) {
                try {
                    TimeUnit.NANOSECONDS.sleep(remaining)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
                remaining = deadline - System.nanoTime()
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
