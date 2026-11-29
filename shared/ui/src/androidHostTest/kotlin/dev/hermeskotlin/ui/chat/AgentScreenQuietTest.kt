package dev.hermeskotlin.ui.chat

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import kotlin.test.Test
import kotlin.test.assertEquals

/** A screen that takes no taps has no accent left to look pressable. */
class AgentScreenQuietTest {

    @Test
    fun aQuietScreensButtonsAndPicksTakeTheQuietFill() {
        listOf(lightColorScheme(primary = Color.Blue), darkColorScheme(primary = Color.Blue)).forEach { scheme ->
            val quiet = scheme.quieted()
            listOf(quiet.primary, quiet.secondary).forEach { assertEquals(scheme.surfaceContainerHighest, it) }
            listOf(quiet.primaryContainer, quiet.secondaryContainer).forEach { assertEquals(scheme.surfaceContainerHigh, it) }
            listOf(quiet.onPrimary, quiet.onSecondary, quiet.onPrimaryContainer, quiet.onSecondaryContainer)
                .forEach { assertEquals(scheme.onSurfaceVariant, it) }
            assertEquals(scheme.surface, quiet.surface)
        }
    }
}
