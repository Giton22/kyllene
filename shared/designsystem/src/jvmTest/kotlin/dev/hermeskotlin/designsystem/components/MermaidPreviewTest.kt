package dev.hermeskotlin.designsystem.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.*
import kotlin.test.assertSame
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class MermaidPreviewTest {
    @Test
    fun reuseAfterDisposalButNotAfterThemeOrSourceChange() = runComposeUiTest {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val renderer = DiagramRenderer { text, dark ->
            calls += text to dark
            ImageBitmap(30, 20)
        }
        val chat = mutableStateOf<DiagramCache?>(DiagramCache())
        val source = mutableStateOf<String?>("graph LR; A-->B")
        val dark = mutableStateOf(false)
        setContent {
            CompositionLocalProvider(LocalDiagramCache provides chat.value, LocalDiagramRenderer provides { renderer }) {
                source.value?.let { DiagramPreview(it, dark.value) }
            }
        }
        fun settle() {
            mainClock.advanceTimeBy(500)
            waitForIdle()
        }
        settle()
        val original = source.value!!
        source.value = null
        settle()
        source.value = original
        settle()
        dark.value = true
        settle()
        source.value = "graph LR; B-->A"
        settle()
        assertEquals(listOf(original to false, original to true, source.value!! to true), calls)
        chat.value = null
        source.value = original
        settle()
        assertEquals(3, calls.size)
        chat.value = DiagramCache()
        settle()
        assertEquals(4, calls.size)
    }

    @Test
    fun aSlowMissDoesNotBlockAnAlreadyRenderedDiagram() = runBlocking {
        val cache = DiagramCache()
        val key = Diagram("graph LR; A-->B", dark = false)
        lateinit var pixels: ImageBitmap
        runComposeUiTest { pixels = ImageBitmap(30, 20) }
        cache.preview(key, DiagramRenderer { _, _ -> pixels })
        val started = CompletableDeferred<Unit>()
        val busy = launch {
            cache.preview(key.copy(dark = true), DiagramRenderer { _, _ -> started.complete(Unit); awaitCancellation() })
        }
        try {
            started.await()
            assertSame(pixels, withTimeoutOrNull(250) {
                cache.preview(key, DiagramRenderer { _, _ -> error("already rendered") })
            })
        } finally {
            busy.cancelAndJoin()
        }
    }

    @Test
    fun rejectedSourceIsRememberedButUnavailableRuntimeIsNot() = runBlocking {
        val cache = DiagramCache()
        val key = Diagram("invalid", dark = false)
        var attempts = 0
        val renderer = DiagramRenderer { _, _ ->
            attempts++
            if (attempts == 1) null else throw DiagramRejected()
        }
        repeat(3) { assertEquals(null, cache.preview(key, renderer)) }
        assertEquals(2, attempts)
        cache.preview(key.copy(source = "different"), renderer)
        assertEquals(3, attempts)
    }
}
