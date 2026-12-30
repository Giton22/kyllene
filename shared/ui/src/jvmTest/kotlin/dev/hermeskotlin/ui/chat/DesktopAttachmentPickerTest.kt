package dev.hermeskotlin.ui.chat

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.Job
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalTestApi::class)
class DesktopAttachmentPickerTest {

    @Test
    fun aReadIsHandedOutAsItStartsAndEndsWithItsFilesHandedOver() = runComposeUiTest {
        val file = File.createTempFile("note", ".txt").apply { writeText("hello") }
        lateinit var picker: AttachmentPicker
        val picked = mutableListOf<String>()
        var atEnd: List<String>? = null
        var read: Job? = null
        setContent {
            picker = rememberAttachmentPicker(
                onPicked = { files -> picked += files.map { it.name } },
                onError = {},
                onReading = { job -> read = job.also { it.invokeOnCompletion { atEnd = picked.toList() } } },
            )
        }
        try {
            runOnIdle {
                picker.attachFiles(listOf(file.path))
                assertNotNull(read)
            }
            waitUntil(timeoutMillis = 10_000) { atEnd != null }
            assertEquals<List<String>?>(listOf(file.name), atEnd)
        } finally {
            file.delete()
        }
    }
}
