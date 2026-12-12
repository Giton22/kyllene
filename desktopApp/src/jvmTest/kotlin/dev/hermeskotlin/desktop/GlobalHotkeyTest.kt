package dev.hermeskotlin.desktop

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertNull

class GlobalHotkeyTest {
    @Test fun aMissingWindowsBindingReleasesTheCaller() {
        val result = FutureTask {
            GlobalHotkey.registerWindows({}) { throw UnsatisfiedLinkError("Unavailable") }
        }
        val caller = thread(isDaemon = true) { result.run() }
        try {
            assertNull(result.get(2, TimeUnit.SECONDS))
        } finally {
            caller.interrupt()
        }
    }
}
