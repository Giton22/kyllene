package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class DraftStoreTest {

    private val home = GatewayUrl.parse("https://hermes.example.ts.net")
    private val work = GatewayUrl.parse("http://100.64.0.2:9119")

    @Test
    fun keepsOneDraftPerChatGatewayAndProfile() = runTest {
        val store = DraftStore(InMemoryKeyValueStore())

        store.set(home, "s1", "first")
        store.set(home, "s2", "second")
        store.set(home, "s1", "coder's", profile = "coder")
        store.set(work, "s1", "work")
        store.set(home, null, "new chat")

        assertEquals("first", store.get(home, "s1"))
        assertEquals("second", store.get(home, "s2"))
        assertEquals("coder's", store.get(home, "s1", profile = "coder"))
        assertEquals("work", store.get(work, "s1"))
        assertEquals("new chat", store.get(home, null))
    }

    @Test
    fun survivesARestart() = runTest {
        val disk = InMemoryKeyValueStore()
        DraftStore(disk).set(home, "s1", "half a thought")

        assertEquals("half a thought", DraftStore(disk).get(home, "s1"))
    }

    @Test
    fun blankTextRemovesTheDraft() = runTest {
        val store = DraftStore(InMemoryKeyValueStore())
        store.set(home, "s1", "draft")

        store.set(home, "s1", "  ")

        assertNull(store.get(home, "s1"))
    }

    @Test
    fun aNewChatsDraftGoesToTheProfileItIsGivenToAfterWhatWasLeftThere() = runTest {
        val disk = InMemoryKeyValueStore()
        val store = DraftStore(disk)
        store.set(home, null, "for work")
        store.set(home, "s1", "stays")
        store.set(work, null, "left there", profile = "ops")

        val here = DraftStore.Place(home, null, null)
        store.edit(here, store.read(here), DraftStore.Place(work, "ops", null), DraftStore.Part("for work, and more"))

        val next = DraftStore(disk)
        assertEquals(listOf(null, "stays"), listOf(null, "s1").map { next.get(home, it) })
        assertEquals("left there\nfor work, and more", next.get(work, null, profile = "ops"))
    }

    @Test
    fun aDraftIsReadAsItIsOnceItIsSaved() = runTest {
        val disk = InMemoryKeyValueStore()
        val written = CompletableDeferred<Unit>()
        val store = DraftStore(object : KeyValueStore by disk {
            override suspend fun put(key: String, value: String) {
                if ("two" in value) written.await()
                disk.put(key, value)
            }
        })
        store.set(home, null, "one")
        launch { store.set(home, null, "two") }
        val read = async { store.get(home, null) }
        runCurrent()
        written.complete(Unit)
        assertEquals("two", read.await())
    }

    @Test
    fun whatWasTypedBeforeADraftWasReadIsSavedAfterIt() = runTest {
        val store = DraftStore(InMemoryKeyValueStore())
        val (here, there) = DraftStore.Place(home, null, "s1") to DraftStore.Place(home, "ops", null)
        store.edit(here, null, here, DraftStore.Part("one"))
        store.edit(here, null, here, DraftStore.Part("two"))
        assertEquals("one\ntwo", store.get(home, "s1"))
        // Also where it goes at the same time.
        store.edit(here, null, there, DraftStore.Part("three"))
        assertEquals(listOf(null, "one\ntwo\nthree"), listOf(store.get(home, "s1"), store.get(home, null, profile = "ops")))
    }

    /** A window's composer, which changes the draft [at] its place. */
    private inner class Window(private val store: DraftStore, private val at: DraftStore.Place) {
        private var own = emptyList<DraftStore.Part>()

        suspend fun reads() = apply { own = store.read(at) }

        /** Saves [text], and returns the draft as it is then. */
        suspend fun saves(text: String, to: DraftStore.Place = at): String? {
            val part = DraftStore.Part(text)
            store.edit(at, own, to, part)
            own = listOf(part)
            return store.get(home, null)
        }
    }

    private val here = DraftStore.Place(home, null, null)
    private val there = DraftStore.Place(home, "ops", null)

    @Test
    fun eachWindowChangesOnlyWhatItSavedOfADraft() = runTest {
        val store = DraftStore(InMemoryKeyValueStore())
        val (one, other) = Window(store, here) to Window(store, here)
        assertEquals("one", one.saves("one"))
        assertEquals("one\na", other.saves("a"))
        assertEquals("one\ntwo\na", one.saves("one\ntwo"))
        assertEquals("one\ntwo\nab", other.saves("ab"))
        assertEquals("ab", one.saves(""))
        assertEquals("ab\nagain", one.saves("again"))
        assertEquals("again", other.saves(" "))
        assertNull(one.saves(""))
    }

    @Test
    fun aDraftAnotherWindowWentOnWithIsNoLongerThisOnesToChange() = runTest {
        val store = DraftStore(InMemoryKeyValueStore())
        val one = Window(store, here)
        one.saves("Do not publish")
        val plan = "Make a plan\nDo not publish\nSend it for review"
        assertEquals(plan, Window(store, here).reads().saves(plan))

        assertEquals("$plan\nNew task", one.saves("New task"))
        assertEquals("$plan\nNew task!", one.saves("New task!"))
        // Nor to take along.
        val late = Window(store, here).reads()
        Window(store, here).reads().saves(plan)
        assertEquals(plan, late.saves("Late", to = there))
        assertEquals("Late", store.get(home, null, profile = "ops"))
    }

    @Test
    fun aDraftMovesWithoutWhatAnotherWindowTypedThere() = runTest {
        val store = DraftStore(InMemoryKeyValueStore())
        val (one, other) = Window(store, here) to Window(store, here)
        one.saves("mine")
        other.saves("of another window")
        assertEquals("of another window", one.saves("mine now", to = there))
        assertEquals("mine now", store.get(home, null, profile = "ops"))
        // A window that had nothing there moves nothing.
        assertEquals("of another window", Window(store, here).saves("", to = there))
        assertEquals("mine now", store.get(home, null, profile = "ops"))
    }

    @Test
    fun aRefusedMessageComesBackAheadOfWhatWasTypedSince() = runTest {
        val store = DraftStore(InMemoryKeyValueStore())
        val window = Window(store, here)
        store.prepend(home, null, "refused", null)
        assertEquals("refused", store.get(home, null))
        store.set(home, null, "")
        window.saves("typed since")
        store.prepend(home, null, "refused", null)
        assertEquals("refused\n\ntyped since", store.get(home, null))
        assertEquals("refused\n\ntyped since, and more", window.saves("typed since, and more"))
    }

    @Test
    fun listsTheChatsWithDraftsButNotTheNewChat() = runTest {
        val store = DraftStore(InMemoryKeyValueStore())
        store.set(home, "s1", "a")
        store.set(home, null, "b")
        store.set(home, "s2", "c", profile = "coder")

        assertEquals(setOf("s1"), store.chatsWithDrafts(home).first())

        store.set(home, "s1", "")
        assertEquals(emptySet(), store.chatsWithDrafts(home).first())
    }
}
