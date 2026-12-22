package dev.hermeskotlin.core.chat

import kotlin.test.Test
import kotlin.test.assertEquals

class SharedChatMediaTest {
    @Test
    fun listsDeliveredFilesNewestFirstAndKeepsTheNewestOccurrence() {
        val messages = listOf(
            ChatMessage.Assistant("old", "MEDIA:/output/old.png MEDIA:/output/reused.png", timestamp = 10.0),
            ChatMessage.User("user", "MEDIA:/output/prompt.png"),
            ChatMessage.Assistant("new", "MEDIA:/output/reused.png MEDIA:/output/notes.pdf", timestamp = 20.0),
            ChatMessage.Assistant("live", "MEDIA:/output/unfinished.png", streaming = true),
        )

        assertEquals(
            listOf("reused.png" to 20.0, "notes.pdf" to 20.0, "old.png" to 10.0),
            sharedChatMedia(messages).map { it.media.name to it.timestamp },
        )
    }

    @Test
    fun includesGeneratedImagesAndOmitsTheirUnservableEchoes() {
        val source = "/output/generated.png"
        val echo = "/sandbox/generated.png"
        val messages = listOf(
            ChatMessage.Assistant("first", "MEDIA:$source", tools = listOf(
                ToolActivity(id = "image", name = "image_generate", generatedImage = GeneratedImage(source, listOf(source, echo))),
            )),
            ChatMessage.Assistant("second", "MEDIA:$echo MEDIA:/output/notes.pdf"),
        )

        assertEquals(listOf("notes.pdf", "generated.png"), sharedChatMedia(messages).map { it.media.name })
    }
}
