package dev.hermeskotlin.desktop

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import dev.hermeskotlin.ui.QuickEntryHotkey
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * Quick entry from any app: Windows' hotkey or a Linux desktop's consent-managed portal session.
 */
class GlobalHotkey private constructor(private val release: () -> Unit) {

    /** Lets go of the hotkey, waiting briefly for it to be free, so registering it again right after works. */
    fun unregister() {
        release()
    }

    companion object {
        private const val ID = 1
        private const val MOD_CONTROL = 0x0002
        private const val MOD_SHIFT = 0x0004
        private const val MOD_NOREPEAT = 0x4000
        private const val VK_SPACE = 0x20
        private const val UNREGISTER_WAIT_MS = 500L

        /**
         * Calls [onPress] off the window thread. Linux reports its asynchronous consent through [onStatus];
         * Windows returns null when another app holds its keys. Other platforms return null.
         */
        fun register(onStatus: (QuickEntryHotkey.Status) -> Unit = {}, onPress: () -> Unit): GlobalHotkey? {
            if (System.getProperty("os.name") == "Linux") {
                val portal = LinuxGlobalShortcut(onPress, { state, trigger ->
                    onStatus(QuickEntryHotkey.Status(when (state) {
                        LinuxGlobalShortcut.State.Binding -> QuickEntryHotkey.State.Binding
                        LinuxGlobalShortcut.State.Bound -> QuickEntryHotkey.State.Bound
                        LinuxGlobalShortcut.State.Unassigned -> QuickEntryHotkey.State.Unassigned
                        LinuxGlobalShortcut.State.Declined -> QuickEntryHotkey.State.Declined
                        LinuxGlobalShortcut.State.Unavailable -> QuickEntryHotkey.State.Unavailable
                    }, trigger))
                })
                return GlobalHotkey(portal::close)
            }
            if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) return null
            return registerWindows(onPress) {
                val id = Kernel32.INSTANCE.GetCurrentThreadId()
                id.takeIf { User32.INSTANCE.RegisterHotKey(null, ID, MOD_CONTROL or MOD_SHIFT or MOD_NOREPEAT, VK_SPACE) }
            }
        }

        internal fun registerWindows(onPress: () -> Unit, bind: () -> Int?): GlobalHotkey? {
            var threadId: Int? = null
            val ready = CountDownLatch(1)
            val waiter = thread(name = "herald-hotkey", isDaemon = true) {
                try {
                    threadId = bind() ?: return@thread
                } catch (_: LinkageError) {
                    return@thread
                } finally {
                    ready.countDown()
                }
                val msg = WinUser.MSG()
                // GetMessage answers 0 on WM_QUIT (unregister) and -1 on a failure; either ends the wait.
                while (User32.INSTANCE.GetMessage(msg, null, 0, 0) > 0) {
                    if (msg.message == WinUser.WM_HOTKEY && msg.wParam.toInt() == ID) onPress()
                }
                User32.INSTANCE.UnregisterHotKey(null, ID)
            }
            ready.await()
            val id = threadId ?: return null
            return GlobalHotkey {
                User32.INSTANCE.PostThreadMessage(id, WinUser.WM_QUIT, WinDef.WPARAM(0), WinDef.LPARAM(0))
                waiter.join(UNREGISTER_WAIT_MS)
            }
        }
    }
}
