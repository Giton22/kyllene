package dev.hermeskotlin.core.cache

import dev.hermeskotlin.core.chat.ChatFilesHistory
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.SharedChatMedia
import dev.hermeskotlin.core.chat.indexChatFiles
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.sessions.SessionMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatFileIndexTest {
    private val gateway = GatewayUrl.parse("https://home.example")
    private val dao = InMemoryOfflineDao()
    private fun cache() = OfflineCache(dao, PlainSealer, EmptyCoroutineContext) { 0L }
    private val index = cache().chatFiles(gateway, "bot", "chat")
    private fun picture(time: Double) = SharedChatMedia(ReplyMedia("/photo.png", "photo.png", true), time)

    @Test
    fun completedRepliesSurviveResetAndReopeningWithoutRecordingInlineBytes() = runTest {
        val reply = ChatMessage.Assistant("a", "MEDIA:/photo.png", timestamp = 3.0)
        val state = ChatState(storedSessionId = "chat", messages = listOf(
            reply, ChatMessage.Assistant("b", "MEDIA:/draft.png", streaming = true),
        ))
        cache().indexChatFiles(gateway, "bot", flowOf(state, state.copy(messages = emptyList())))
        index.record(listOf(picture(2.0), SharedChatMedia(ReplyMedia("data:image/png;base64,YQ==", "x", true), 4.0)))
        val reopened = cache().chatFiles(gateway, "bot", "chat")
        val history = ChatFilesHistory(reopened) { _, _ -> emptyList() }
        assertEquals(listOf(picture(3.0)), history.loadThrough(24).entries)
    }

    @Test
    fun aFullLocalPageDoesNotHideNewerUnseenFiles() = runTest {
        index.record(listOf(picture(1.0)))
        val history = ChatFilesHistory(index) { offset, limit ->
            if (offset == 0) List(limit) { SessionMessage(id = it + 10L, role = "user", timestamp = it + 10.0) }
            else listOf(SessionMessage(id = 2, role = "assistant", content = JsonPrimitive("MEDIA:/new.png"), timestamp = 2.0))
        }
        assertEquals("new.png", history.loadThrough(1, images = true).entries.first().media.name)
    }

    @Test
    fun reopeningHistorySkipsEncryptionForUnchangedFiles() = runTest {
        var writes = 0
        val counting = object : Sealer by PlainSealer {
            override suspend fun seal(plain: String) = PlainSealer.seal(plain).also { writes++ }
        }
        val files = OfflineCache(dao, counting, EmptyCoroutineContext) { 0L }.chatFiles(gateway, "bot", "chat")
        files.record(listOf(picture(2.0)))
        files.record(listOf(picture(2.0)))
        files.record(listOf(picture(1.0)))
        assertEquals(1, writes)
    }

    @Test
    fun filesPagesPersistAndMergeWithNewerDeliveries() = runTest {
        val first = ChatFilesHistory(index) { _, _ ->
            listOf(SessionMessage(id = 1, role = "assistant", content = JsonPrimitive("MEDIA:/notes.pdf"), timestamp = 1.0))
        }
        first.loadThrough(24)
        index.record(listOf(picture(3.0)))
        val next = ChatFilesHistory(index) { _, _ ->
            listOf(SessionMessage(id = 2, role = "assistant", content = JsonPrimitive("MEDIA:/photo.png"), timestamp = 5.0))
        }
        val result = next.loadThrough(24)
        assertEquals(listOf("photo.png", "notes.pdf"), result.entries.map { it.media.name })
        assertEquals(5.0, result.entries.first().timestamp)
    }

    @Test
    fun pagesLocalMatchesAfterGatewayHistoryEndsAndKeepsFilesOnReadFailure() = runTest {
        val entries = (50 downTo 1).map { number ->
            SharedChatMedia(ReplyMedia("/$number.png", "$number.png", true), number.toDouble())
        }
        index.record(entries + SharedChatMedia(ReplyMedia("/notes.pdf", "notes.pdf", false), 51.0))
        var reads = 0
        var preview = emptyList<SharedChatMedia>()
        val history = ChatFilesHistory(index) { _, _ ->
            assertEquals(entries.take(25), preview)
            reads++
            emptyList()
        }
        val first = history.loadThrough(24, images = true) { preview = it.entries }
        assertEquals(entries.take(25), first.entries)
        assertEquals(entries.take(49), history.loadThrough(48, images = true).entries)
        assertEquals(entries, history.loadThrough(72, images = true).entries)
        assertEquals(1, reads)
        val offline = ChatFilesHistory(index) { _, _ -> null }.loadThrough(24, images = true)
        assertTrue(offline.failed)
        assertEquals(first.entries, offline.entries)
    }

    @Test
    fun deletingAChatWhileSealingCannotBringItsFilesBack() = runTest {
        val release = CompletableDeferred<Unit>()
        val slow = object : Sealer by PlainSealer {
            override suspend fun seal(plain: String): ByteArray {
                release.await()
                return PlainSealer.seal(plain)
            }
        }
        val cache = OfflineCache(dao, slow, EmptyCoroutineContext) { 0L }
        val files = cache.chatFiles(gateway, "bot", "chat")
        val save = launch(start = CoroutineStart.UNDISPATCHED) { files.record(listOf(picture(1.0))) }
        val delete = launch(start = CoroutineStart.UNDISPATCHED) { cache.forgetChat(gateway, "bot", "chat") }
        release.complete(Unit)
        save.join()
        delete.join()
        assertTrue(files.read().isEmpty())
    }

    @Test
    fun isolatesOwnersAndClearsOnDeletionAndSignOut() = runTest {
        val cache = cache()
        val other = cache.chatFiles(GatewayUrl.parse("https://other.example"), "bot", "chat")
        val sibling = cache.chatFiles(gateway, "bot", "other")
        val profile = cache.chatFiles(gateway, null, "chat")
        index.record(listOf(picture(1.0)))
        for (separate in listOf(other, sibling, profile)) {
            assertTrue(separate.read().isEmpty())
            separate.record(listOf(picture(2.0)))
        }
        cache.forgetChat(gateway, "bot", "chat")
        assertTrue(index.read().isEmpty())
        assertEquals(1, sibling.read().size)
        cache.forgetProfile(gateway, "bot")
        assertTrue(sibling.read().isEmpty())
        assertEquals(1, profile.read().size)
        cache.forgetGateway(gateway)
        assertTrue(profile.read().isEmpty())
        assertEquals(1, other.read().size)
    }
}
