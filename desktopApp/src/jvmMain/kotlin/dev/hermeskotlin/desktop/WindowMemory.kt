package dev.hermeskotlin.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.util.WeakHashMap
import javax.swing.SwingUtilities

/** Where the window was and how big, so it opens there again, as Hermes Desktop's does. */
data class SavedWindow(val x: Int, val y: Int, val width: Int, val height: Int, val maximized: Boolean) {

    fun encode() = "$x,$y,$width,$height,$maximized"

    /**
     * Whether enough of its title strip is on a screen there is now to grab it (a monitor may have gone): a
     * sliver at an edge isn't, as a mouse could hardly find it.
     */
    fun onScreen(screens: List<Rectangle>): Boolean = screens.any { screen ->
        val strip = screen.intersection(Rectangle(x, y + 8, width, 32))
        !strip.isEmpty && strip.width >= MIN_GRAB_WIDTH && strip.height >= MIN_GRAB_HEIGHT
    }

    companion object {
        fun decode(text: String): SavedWindow? {
            val parts = text.split(',')
            if (parts.size != 5) return null
            val (x, y, w, h) = parts.take(4).map { it.toIntOrNull() ?: return null }
            if (w < MIN_EDGE || h < MIN_EDGE) return null
            return SavedWindow(x, y, w, h, parts[4] == "true")
        }

        private const val MIN_EDGE = 200
        private const val MIN_GRAB_WIDTH = 100
        private const val MIN_GRAB_HEIGHT = 20
    }
}

object WindowMemory {
    private const val KEY = "desktop.window"

    /** The last chat window's bounds: a chat popped out opens as big as the one before it. */
    const val CHAT_KEY = "desktop.chatWindow"

    private const val READ_TIMEOUT_MS = 2_000L

    private class Loaded(val window: SavedWindow?)

    private val cacheLock = Any()
    private val cached = WeakHashMap<KeyValueStore, MutableMap<String, SavedWindow?>>()

    /**
     * Loads [key] from [store] off the Swing EDT into the in-memory cache, so windows opened later on the EDT
     * can read their bounds immediately without calling [runBlocking].
     */
    fun preload(store: KeyValueStore, key: String = KEY) {
        if (SwingUtilities.isEventDispatchThread()) return
        loadIntoCache(store, key, READ_TIMEOUT_MS)
    }

    /**
     * The window as last left, read before it opens; null the first time, or when it would open off every screen.
     * On the Swing EDT this reads only the in-memory cache and never blocks on [store], preventing a deadlock when
     * a `Dispatchers.Main` coroutine holds the store's mutex across `Dispatchers.IO`.
     */
    fun read(store: KeyValueStore, key: String = KEY): SavedWindow? =
        read(store, key, ::currentScreens)

    internal fun read(
        store: KeyValueStore,
        key: String = KEY,
        screens: () -> List<Rectangle> = ::currentScreens,
        isEdt: () -> Boolean = SwingUtilities::isEventDispatchThread,
        timeoutMs: Long = READ_TIMEOUT_MS,
    ): SavedWindow? {
        val saved = if (isEdt()) cachedWindow(store, key) else loadIntoCache(store, key, timeoutMs)
        return saved?.takeIf { it.onScreen(screens()) }
    }

    /** The last known bounds for [key] without touching [store] or blocking the caller's thread. */
    fun cached(
        store: KeyValueStore,
        key: String = KEY,
        screens: () -> List<Rectangle> = ::currentScreens,
    ): SavedWindow? = cachedWindow(store, key)?.takeIf { it.onScreen(screens()) }

    /** The state a window opens with: where it was, or [default] centred. */
    fun initial(saved: SavedWindow?, default: DpSize): Triple<WindowPlacement, WindowPosition, DpSize> = when (saved) {
        null -> Triple(WindowPlacement.Floating, WindowPosition.PlatformDefault, default)
        else -> Triple(
            if (saved.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            WindowPosition(saved.x.dp, saved.y.dp),
            DpSize(saved.width.dp, saved.height.dp),
        )
    }

    /** Keeps [state] saved as it moves and resizes, a moment after it settles. A maximized window keeps its floating bounds. */
    @OptIn(FlowPreview::class)
    @Composable
    fun Remember(state: WindowState, store: KeyValueStore, saved: SavedWindow?, key: String = KEY) {
        LaunchedEffect(state) {
            var floating: SavedWindow? = saved
            snapshotFlow { Triple(state.placement, state.position, state.size) }
                .distinctUntilChanged()
                .debounce(500)
                .collect { (placement, position, size) ->
                    val maximized = placement == WindowPlacement.Maximized
                    if (placement == WindowPlacement.Floating && position.isSpecified) {
                        floating = SavedWindow(position.x.value.toInt(), position.y.value.toInt(), size.width.value.toInt(), size.height.value.toInt(), false)
                    }
                    val bounds = floating ?: return@collect
                    rememberBounds(store, key, bounds.copy(maximized = maximized))
                }
        }
    }

    internal suspend fun rememberBounds(store: KeyValueStore, key: String, bounds: SavedWindow) {
        putCached(store, key, bounds)
        try {
            withContext(Dispatchers.IO) { store.put(key, bounds.encode()) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ignore storage write failures; the in-memory bounds remain cached for this session.
        }
    }

    private fun loadIntoCache(store: KeyValueStore, key: String, timeoutMs: Long): SavedWindow? {
        val loaded = runCatching {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) { Loaded(store.get(key)?.let(SavedWindow::decode)) }
            }
        }.getOrNull()
        return if (loaded != null) {
            putCached(store, key, loaded.window)
            loaded.window
        } else {
            cachedWindow(store, key)
        }
    }

    private fun cachedWindow(store: KeyValueStore, key: String): SavedWindow? =
        synchronized(cacheLock) { cached[store]?.get(key) }

    private fun putCached(store: KeyValueStore, key: String, bounds: SavedWindow?) {
        synchronized(cacheLock) {
            cached.getOrPut(store) { mutableMapOf() }[key] = bounds
        }
    }

    private fun currentScreens(): List<Rectangle> = runCatching {
        GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.defaultConfiguration.bounds }
    }.getOrDefault(emptyList())
}
