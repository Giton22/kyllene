package dev.hermeskotlin.desktop

import kotlin.test.Test
import kotlin.test.assertEquals

class QuickEntryTest {
    @Test
    fun parsesEnglishShortcutHints() {
        assertEquals(
            listOf(
                ShortcutHint("Enter", "to send"),
                ShortcutHint("Tab", "to switch"),
                ShortcutHint("Esc", "to close"),
            ),
            parseShortcutHints("Enter to send · Tab to switch · Esc to close"),
        )
    }

    @Test
    fun parsesColonAndCompactLocalizedHints() {
        assertEquals(
            listOf(
                ShortcutHint("Enter", "küldés"),
                ShortcutHint("Tab", "váltás"),
                ShortcutHint("Esc", "bezárás"),
            ),
            parseShortcutHints("Enter: küldés · Tab: váltás · Esc: bezárás"),
        )
        assertEquals(
            listOf(
                ShortcutHint("Enter", "发送"),
                ShortcutHint("Tab", "切换"),
                ShortcutHint("Esc", "关闭"),
            ),
            parseShortcutHints("Enter 发送 · Tab 切换 · Esc 关闭"),
        )
    }
}
