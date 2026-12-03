package dev.hermeskotlin.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CheckpointDiffFormatTest {

    @Test
    fun parsesSingleFileGitStat() {
        val stat = " backup.sh | 4 +++-\n 1 file changed, 3 insertions(+), 1 deletion(-)"
        assertEquals(DiffStat(listOf("backup.sh"), insertions = 3, deletions = 1), parseDiffStat(stat))
    }

    @Test
    fun parsesMultiFileAndCrlfGitStat() {
        val stat = " a.kt | 2 ++\r\n b.kt | 5 -----\r\n 2 files changed, 2 insertions(+), 5 deletions(-)"
        assertEquals(DiffStat(listOf("a.kt", "b.kt"), insertions = 2, deletions = 5), parseDiffStat(stat))
    }

    @Test
    fun parsesInsertionsOnlyStat() {
        val stat = " prune.sh | 8 ++++++++\n 1 file changed, 8 insertions(+)"
        assertEquals(DiffStat(listOf("prune.sh"), insertions = 8, deletions = 0), parseDiffStat(stat))
    }

    @Test
    fun returnsNullForUnrecognizedOrBlankStat() {
        assertNull(parseDiffStat(""))
        assertNull(parseDiffStat("   \n  "))
        assertNull(parseDiffStat("custom stat output"))
    }

    @Test
    fun classifiesUnifiedDiffLines() {
        assertEquals(DiffLineKind.FileHeader, classifyDiffLine("diff --git a/backup.sh b/backup.sh"))
        assertEquals(DiffLineKind.FileHeader, classifyDiffLine("index 1234567..89abcde 100755"))
        assertEquals(DiffLineKind.FileHeader, classifyDiffLine("--- a/backup.sh"))
        assertEquals(DiffLineKind.FileHeader, classifyDiffLine("+++ b/backup.sh"))
        assertEquals(DiffLineKind.Hunk, classifyDiffLine("@@ -12,7 +12,9 @@ DEST=/mnt/nas/backups"))
        assertEquals(DiffLineKind.Added, classifyDiffLine("+echo \"done\""))
        assertEquals(DiffLineKind.Removed, classifyDiffLine("-echo \"old\""))
        assertEquals(DiffLineKind.Context, classifyDiffLine(" exit 0"))
        assertEquals(DiffLineKind.Context, classifyDiffLine(""))
    }
}
