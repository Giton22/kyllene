package dev.hermeskotlin.designsystem.components

import kotlin.test.*

class MermaidTest {
    @Test fun settledFencesOnly() {
        val source = "flowchart LR\nA --> B"
        assertTrue(canPreview("Mermaid", source, false))
        assertFalse(canPreview("mermaid", source, true))
        assertFalse(canPreview("html", source, false))
        assertFalse(canPreview("mermaid", "A".repeat(8193), false))
        assertFalse(canPreview("mermaid", "---\nconfig: {}\n---\n$source", false))
        assertFalse(canPreview("mermaid", "%%{init: {}}%%\n$source", false))
    }
}
