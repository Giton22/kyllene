package dev.hermeskotlin.desktop

import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Rectangle
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowMemoryTest {

    @Test
    fun aWindowReadsBackAsSaved() {
        val saved = SavedWindow(-1200, 40, 1100, 780, maximized = true)
        assertEquals(saved, SavedWindow.decode(saved.encode()))
    }

    @Test
    fun anythingElseReadsAsNone() {
        assertNull(SavedWindow.decode(""))
        assertNull(SavedWindow.decode("1,2,3,4"))
        assertNull(SavedWindow.decode("a,2,800,600,false"))
        assertNull(SavedWindow.decode("0,0,40,600,false"))
    }

    @Test
    fun aWindowOnAMonitorThatWentIsNotReopenedThere() {
        val laptop = listOf(Rectangle(0, 0, 1920, 1080))
        assertTrue(SavedWindow(100, 100, 800, 600, false).onScreen(laptop))
        assertFalse(SavedWindow(2400, 100, 800, 600, false).onScreen(laptop))
        // Only a few pixels of its title strip left on the screen: too little to grab.
        assertFalse(SavedWindow(1915, 100, 800, 600, false).onScreen(laptop))
        assertTrue(SavedWindow(1700, 100, 800, 600, false).onScreen(laptop))
    }

    @Test
    fun readingChatWindowBoundsOnEdtDoesNotDeadlockWhileMainCoroutineWritesStore(): Unit = runBlocking {
        val saved = SavedWindow(120, 120, 640, 800, maximized = false)
        val store = MutexBackedStore(mapOf(WindowMemory.CHAT_KEY to saved.encode()))
        val writer = CoroutineScope(Dispatchers.Main).launch {
            store.put("chat.seen.v1.test", "updated-during-turn")
        }
        withTimeout(2_000) { store.writeEnteredIo.await() }

        val edtThread = AtomicReference<Thread?>(null)
        val readDone = CompletableDeferred<Unit>()
        SwingUtilities.invokeLater {
            edtThread.set(Thread.currentThread())
            // Let the IO disk commit finish so the Main coroutine queues its resume (and mutex.unlock) onto the EDT.
            store.allowIoFinish.complete(Unit)
            WindowMemory.read(store, WindowMemory.CHAT_KEY)
            readDone.complete(Unit)
        }

        try {
            val finished = withTimeoutOrNull(1_500) {
                readDone.await()
                writer.join()
                true
            }
            assertNotNull(finished, "WindowMemory.read deadlocked AWT-EventQueue-0 while a Main coroutine held the store mutex")
        } finally {
            store.allowIoFinish.complete(Unit)
            if (!readDone.isCompleted) {
                edtThread.get()?.interrupt()
                withTimeoutOrNull(1_000) { readDone.await() }
            }
            withTimeoutOrNull(1_000) { writer.join() }
        }
    }

    @Test
    fun preloadedChatWindowBoundsReturnOnEdtWithoutBlockingContendedStore(): Unit = runBlocking {
        val laptop = listOf(Rectangle(0, 0, 1920, 1080))
        val saved = SavedWindow(140, 100, 700, 860, maximized = false)
        val store = MutexBackedStore(mapOf(WindowMemory.CHAT_KEY to saved.encode()))
        WindowMemory.preload(store, WindowMemory.CHAT_KEY)

        val writer = CoroutineScope(Dispatchers.Main).launch {
            store.put("chat.seen.v1.test", "updated-during-turn")
        }
        withTimeout(2_000) { store.writeEnteredIo.await() }

        val cachedResult = CompletableDeferred<SavedWindow?>()
        val readResult = CompletableDeferred<SavedWindow?>()
        SwingUtilities.invokeLater {
            store.allowIoFinish.complete(Unit)
            cachedResult.complete(WindowMemory.cached(store, WindowMemory.CHAT_KEY) { laptop })
            readResult.complete(WindowMemory.read(store, WindowMemory.CHAT_KEY, screens = { laptop }))
        }

        try {
            assertEquals(saved, withTimeout(1_500) { cachedResult.await() })
            assertEquals(saved, withTimeout(1_500) { readResult.await() })
            withTimeout(1_500) { writer.join() }
        } finally {
            store.allowIoFinish.complete(Unit)
            withTimeoutOrNull(1_000) { writer.join() }
        }
    }

    @Test
    fun rememberBoundsUpdatesCacheImmediatelyAndPersistsOffEdt(): Unit = runBlocking {
        val laptop = listOf(Rectangle(0, 0, 1920, 1080))
        val putOnEdt = AtomicReference<Boolean?>(null)
        val backing = InMemoryKeyValueStore()
        val store = object : KeyValueStore by backing {
            override suspend fun put(key: String, value: String) {
                putOnEdt.set(SwingUtilities.isEventDispatchThread())
                backing.put(key, value)
            }
        }
        val resized = SavedWindow(200, 150, 740, 910, maximized = false)

        withContext(Dispatchers.Main) {
            WindowMemory.rememberBounds(store, WindowMemory.CHAT_KEY, resized)
        }

        assertEquals(false, putOnEdt.get(), "WindowMemory.rememberBounds must persist off the Swing EDT")
        assertEquals(resized.encode(), backing.get(WindowMemory.CHAT_KEY))
        assertEquals(resized, WindowMemory.cached(store, WindowMemory.CHAT_KEY) { laptop })
    }

    @Test
    fun cachedBoundsStillCheckCurrentScreensWhenMonitorGoes(): Unit = runBlocking {
        val saved = SavedWindow(2400, 100, 700, 820, maximized = false)
        val store = InMemoryKeyValueStore().apply { put(WindowMemory.CHAT_KEY, saved.encode()) }
        WindowMemory.preload(store, WindowMemory.CHAT_KEY)

        val dual = listOf(Rectangle(0, 0, 1920, 1080), Rectangle(1920, 0, 1920, 1080))
        val single = listOf(Rectangle(0, 0, 1920, 1080))

        assertEquals(saved, WindowMemory.cached(store, WindowMemory.CHAT_KEY) { dual })
        assertNull(WindowMemory.cached(store, WindowMemory.CHAT_KEY) { single })
    }

    @Test
    fun offEdtReadTimesOutCleanlyWhenStoreHangs() {
        val laptop = listOf(Rectangle(0, 0, 1920, 1080))
        val hung = object : KeyValueStore {
            override suspend fun get(key: String): String? = CompletableDeferred<String?>().await()
            override suspend fun put(key: String, value: String) = Unit
            override suspend fun remove(key: String) = Unit
        }

        val result = WindowMemory.read(hung, WindowMemory.CHAT_KEY, screens = { laptop }, isEdt = { false }, timeoutMs = 100)
        assertNull(result)
    }

    /** Models LinuxKeyValueStore / FileKeyValueStore: holds a coroutine Mutex across Dispatchers.IO. */
    private class MutexBackedStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {
        private val mutex = Mutex()
        private val values = initial.toMutableMap()
        val writeEnteredIo = CompletableDeferred<Unit>()
        val allowIoFinish = CompletableDeferred<Unit>()

        override suspend fun get(key: String): String? = mutex.withLock { values[key] }

        override suspend fun put(key: String, value: String) = mutex.withLock {
            withContext(Dispatchers.IO) {
                writeEnteredIo.complete(Unit)
                allowIoFinish.await()
                values[key] = value
            }
        }

        override suspend fun remove(key: String) {
            mutex.withLock {
                withContext(Dispatchers.IO) { values.remove(key) }
            }
        }
    }
}
