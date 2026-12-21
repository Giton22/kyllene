package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.media.GatewayFile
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

    @Test fun previewAndOrdinaryCardsUseTheirOwnPaths() = runTest {
        val files = WidgetFiles(Unit, { error("unexpected preview") }, {
            FileDownload.Ready(it.path.encodeToByteArray())
        })
        val path = "/tmp/a%20b.html"
        val preview: suspend () -> FileDownload = { files.download(GatewayFile.fromLink(path)!!) }
        val shown = openCardDownload(files, path, preview)
        val ordinary = openCardDownload(files, path, null)
        assertEquals("/tmp/a b.html", assertIs<FileDownload.Ready>(shown).bytes.decodeToString())
        assertEquals(path, assertIs<FileDownload.Ready>(ordinary).bytes.decodeToString())
    }
}
