package ru.souz.runtime.sandbox.local

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString

/**
 * A Windows job object that holds a command's whole process tree. Programs that Git bash starts through the MSYS
 * runtime are not Windows descendants of it, so `ProcessHandle.descendants()` misses them; a process started by a job
 * member joins the job. Do not leave a running command untracked if Windows refuses assignment.
 */
internal class WindowsJob private constructor(private val handle: Pointer) {
    /** Assign immediately after start to minimize the window in which children can escape the job. */
    fun assign(process: Process) {
        val kernel32 = Kernel32.INSTANCE
        val processHandle = kernel32.OpenProcess(PROCESS_SET_QUOTA or PROCESS_TERMINATE, false, process.pid().toInt())
        if (processHandle != null) {
            try {
                if (!process.isAlive || kernel32.AssignProcessToJobObject(handle, processHandle)) return
            } finally {
                kernel32.CloseHandle(processHandle)
            }
        }
        // A short command can finish before we open or assign its process handle.
        if (process.isAlive) {
            process.destroyForcibly()
            error("Windows could not track the command's child processes. The command was stopped.")
        }
    }

    fun terminate() {
        Kernel32.INSTANCE.TerminateJobObject(handle, 1)
    }

    fun close() {
        Kernel32.INSTANCE.CloseHandle(handle)
    }

    companion object {
        private const val PROCESS_TERMINATE = 0x0001
        private const val PROCESS_SET_QUOTA = 0x0100

        /** Created before the command starts, so loading JNA does not delay [assign]. Null on other hosts. */
        fun create(): WindowsJob? {
            if (!isWindowsHost) return null
            val handle = checkNotNull(Kernel32.INSTANCE.CreateJobObjectW(null, null)) {
                "Windows could not create a job to track the command's child processes."
            }
            return WindowsJob(handle)
        }
    }

    @Suppress("FunctionName", "FunctionNaming")
    private interface Kernel32 : Library {
        fun CreateJobObjectW(attributes: Pointer?, name: WString?): Pointer?
        fun OpenProcess(access: Int, inheritHandle: Boolean, processId: Int): Pointer?
        fun AssignProcessToJobObject(job: Pointer, process: Pointer): Boolean
        fun TerminateJobObject(job: Pointer, exitCode: Int): Boolean
        fun CloseHandle(handle: Pointer): Boolean

        companion object {
            val INSTANCE: Kernel32 by lazy { Native.load("kernel32", Kernel32::class.java) }
        }
    }
}
