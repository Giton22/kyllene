package dev.hermeskotlin.ui.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class OpenDownloadTest {
    @Test fun transportFailureAllowsRetryWithoutSwallowingCancellation() = runTest {
        var requests = 0
        val fetch: suspend () -> FileDownload = {
            when (++requests) {
                1 -> error("connection closed before headers")
                2 -> FileDownload.Ready(byteArrayOf(42))
                else -> throw CancellationException()
            }
        }
        assertEquals(FileDownload.Failed(FileProblem.Unreachable), fileActionDownload(fetch))
        assertIs<FileDownload.Ready>(fileActionDownload(fetch))
        assertFailsWith<CancellationException> { fileActionDownload(fetch) }
    }
}
