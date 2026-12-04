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
        assertNull(parseDiffStat(" 3 files changed, 12 insertions(+), 4 deletions(-)"))
    }

    @Test
    fun parsesFileNameContainingPipeSeparator() {
        val stat = " a | b.kt | 2 ++\n 1 file changed, 2 insertions(+)"
        assertEquals(listOf("a | b.kt"), parseDiffStat(stat)?.files)
    }

    @Test
    fun parsesElidedMultiFileStatUsingSummaryFileCount() {
        val stat = " a.kt | 2 ++\n b.kt | 3 ---\n ...\n 12 files changed, 40 insertions(+), 10 deletions(-)"
        val parsed = parseDiffStat(stat)
        assertEquals(DiffStat(listOf("a.kt", "b.kt"), insertions = 40, deletions = 10, fileCount = 12), parsed)
        assertEquals(11, parsed?.extraFiles)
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
        assertEquals(DiffLineKind.Added, classifyDiffLine("+++count;"))
        assertEquals(DiffLineKind.Removed, classifyDiffLine("----"))
        assertEquals(DiffLineKind.Removed, classifyDiffLine("---delete"))
        assertEquals(DiffLineKind.Context, classifyDiffLine(" exit 0"))
        assertEquals(DiffLineKind.Context, classifyDiffLine(""))
    }

    @Test
    fun classifiesMultiFileHunksWithoutMisclassifyingTripleMinusOrPlusContent() {
        val lines = listOf(
            "--- a/notes.md",
            "+++ b/notes.md",
            "@@ -1,3 +1,3 @@",
            "----",
            "--- comment",
            "+++ note",
            "diff --git a/b.kt b/b.kt",
            "index 1111111..2222222 100644",
            "--- a/b.kt",
            "+++ b/b.kt",
            "@@ -1 +1 @@",
            "+val x = 1",
            "--- a/c.kt",
            "+++ b/c.kt",
            "@@ -1 +1 @@",
            "-val y = 2",
        )
        assertEquals(
            listOf(
                DiffLineKind.FileHeader,
                DiffLineKind.FileHeader,
                DiffLineKind.Hunk,
                DiffLineKind.Removed,
                DiffLineKind.Removed,
                DiffLineKind.Added,
                DiffLineKind.FileHeader,
                DiffLineKind.FileHeader,
                DiffLineKind.FileHeader,
                DiffLineKind.FileHeader,
                DiffLineKind.Hunk,
                DiffLineKind.Added,
                DiffLineKind.FileHeader,
                DiffLineKind.FileHeader,
                DiffLineKind.Hunk,
                DiffLineKind.Removed,
            ),
            classifyDiffLines(lines),
        )
    }

    @Test
    fun trimsOverlongDiffLine() {
        val longLine = "+" + "a".repeat(DIFF_LINE_MAX_CHARS + 500)
        val trimmed = trimDiffLine(longLine)
        assertEquals(DIFF_LINE_MAX_CHARS + 1, trimmed.length)
        assertEquals('…', trimmed.last())
        assertEquals("+short", trimDiffLine("+short"))
    }
}
