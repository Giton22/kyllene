package dev.hermeskotlin.designsystem.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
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
}
