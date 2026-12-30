package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.core.sessions.KnownProfile
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.chat.BotIdentity
import dev.hermeskotlin.ui.chat.ChatTarget
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AllChatsTest {

    private val url: GatewayUrl = SavedGateway("https://hermes.example.ts.net").gatewayUrl
    private val home = KnownProfile("default", "Home")
    private val research = KnownProfile("research", "Research")

    /** Noon on day 1000 of the epoch, in seconds; the tests' days are UTC. */
    private val now = 1_000 * DAY + DAY / 2
    private val utcDay: (Long) -> Long = { it / 86_400_000L }

    private fun chat(
        id: String,
        activeAt: Double = now - 60,
        profile: KnownProfile = home,
        pinned: Boolean = false,
        status: RowStatus? = null,
        draft: Boolean = false,
        project: Project? = null,
        title: String = id,
        filter: SessionListFilter = SessionListFilter.Chats,
    ) = OwnedChat(ChatOwner(url, profile), filter, SessionSummary(id, title = title, lastActive = activeAt, pinned = pinned), status, draft, project)

    private fun project(id: String, label: String, path: String?) = Project(id, label, path, sessionCount = 1)

    private fun List<OwnedChat>.ids() = map { it.session.id }
    private fun List<ChatSection>.outline() = map { it.id.substringAfter(':') to it.chats.ids() }

    @Test
    fun oneChatIdInTwoProfilesIsTwoRows() {
        assertNotEquals(chat("a").key, chat("a", profile = research).key)
    }

    private val profiles = listOf("a", "b", "c").map { KnownProfile(it) }

    @Test
    fun aTappedProfileIsPickedOrTakenOutAndAllOfThemAreAsGoodAsNone() {
        val (a, b, c) = profiles
        val none = emptySet<String>()
        assertEquals(setOf("a"), none.picking(a, profiles))
        assertEquals(setOf("a", "b"), setOf("a").picking(b, profiles))
        assertEquals(none, setOf("a").picking(a, profiles))
        assertEquals(none, setOf("a", "b").picking(c, profiles))
        assertEquals(none, setOf("a", "b").picking(null, profiles))
    }

    @Test
    fun aNewChatFromTheListIsOfAProfileThatIsInIt() {
        val (a, b) = profiles
        val hidden = profiles[2].copy(hidden = true)
        val state = AllChatsUiState(on = true, gateway = url, profiles = listOf(a, b, hidden))
        // The one in use, when it is.
        assertEquals(b, state.startsIn("b"))
        assertEquals(b, state.copy(picked = setOf("a", "b")).startsIn("b"))
        assertEquals(a, state.startsIn("c"))
        assertEquals(b, state.copy(picked = setOf("b")).startsIn("a"))
        // It isn't known yet which that is.
        assertNull(state.startsIn(null))
        assertEquals(b, state.copy(picked = setOf("b")).startsIn(null))
        // With all of them hidden there is none to be of.
        assertNull(state.copy(profiles = listOf(hidden)).startsIn("c"))
    }

    @Test
    fun aChatIsOfTheProfileItNamesElseOfTheOneItsGatewayRunsAs() {
        val gateway = SavedGateway("https://hermes.example.ts.net")
        val listed = ListedProfiles(on = true, gateway = gateway.gatewayUrl, profiles = profiles, launch = "a")
        fun ownerOf(profile: String?, runsAs: String? = null, bot: BotIdentity? = null, id: String? = "s1", of: ListedProfiles = listed) =
            of.ownerOf(ChatTarget(gateway, id, null, profile = profile, bot = bot), runsAs)?.name
        assertEquals("b", ownerOf("b"))
        assertEquals("c", ownerOf(null, runsAs = "c"))
        assertNull(ownerOf(null))
        assertNull(ownerOf("gone"))
        // A new one only by its name: whose one without is, the gateway settles as it is sent.
        assertEquals("b", ownerOf("b", id = null))
        assertNull(ownerOf(null, runsAs = "c", id = null))
        assertEquals("a", listed.launchName(gateway.gatewayUrl))
        assertNull(listed.launchName(SavedGateway("https://office.example.ts.net").gatewayUrl))
        assertNull(listed.copy(on = false).launchName(gateway.gatewayUrl))
        assertNull(listed.copy(launch = "gone").launchName(gateway.gatewayUrl))
        // A bot's permanent chat says so itself, and with one profile in the sidebar there is nothing to tell apart.
        assertNull(ownerOf("b", bot = BotIdentity("b", "Bee")))
        assertNull(ownerOf("b", of = listed.copy(on = false)))
        assertNull(listed.ownerOf(ChatTarget(SavedGateway("https://office.example.ts.net"), null, null, profile = "b"), null))
    }

    @Test
    fun aNewChatIsOfferedToTheProfilesListedAndNotToAHiddenOne() {
        val fresh = ChatTarget(SavedGateway("https://hermes.example.ts.net"), null, null)
        val listed = ListedProfiles(on = true, gateway = fresh.gateway.gatewayUrl, profiles = listOf(KnownProfile("a"), KnownProfile("b", hidden = true)))
        // Also while it isn't known whose it is.
        assertEquals(listOf("a"), listed.offeredTo(fresh).map { it.name })
        assertEquals(listOf("a"), listed.offeredTo(fresh.copy(profile = "a")).map { it.name })
        // With the chats of one profile listed, or those of another gateway, it isn't.
        assertEquals(emptyList(), listed.copy(on = false).offeredTo(fresh))
        assertEquals(emptyList(), listed.offeredTo(ChatTarget(SavedGateway("https://office.example.ts.net"), null, null)))
    }

    @Test
    fun aNewChatThatNamesNoProfileHasNoKnownOwnerWhoeverIsInTheList() {
        val fresh = ChatTarget(SavedGateway("https://hermes.example.ts.net"), null, null)
        val listed = ListedProfiles(on = true, gateway = fresh.gateway.gatewayUrl, profiles = profiles)
        assertTrue(listed.isOwnerUnknown(fresh))
        assertTrue(listed.copy(profiles = emptyList()).isOwnerUnknown(fresh))
        assertFalse(listed.isOwnerUnknown(fresh.copy(profile = "b")))
        assertFalse(listed.isOwnerUnknown(fresh.copy(storedSessionId = "s1")))
        assertFalse(listed.isOwnerUnknown(fresh.copy(bot = BotIdentity("b", "Bee"))))
        // With one profile in the sidebar the greeting speaks of the default one, as ever.
        assertFalse(listed.copy(on = false).isOwnerUnknown(fresh))
    }

    @Test
    fun aSignInThatRanOutIsThatOfItsOwnGatewayOnly() {
        val left = AllChatsUiState(on = true, gateway = url, sessionExpired = true)
        assertTrue(left.expiredOn(url))
        assertFalse(left.expiredOn(GatewayUrl.parse("https://office.example.ts.net")))
        assertFalse(left.copy(sessionExpired = false).expiredOn(url))
    }

    @Test
    fun aChatIsInTheGroupOfItsMostPressingState() {
        assertEquals(StatusGroup.NeedsYou, statusGroup(RowStatus(waiting = Waiting.Approval, running = true)))
        assertEquals(StatusGroup.Running, statusGroup(RowStatus(running = true, unread = true)))
        assertEquals(StatusGroup.NewReply, statusGroup(RowStatus(unread = true)))
        assertEquals(StatusGroup.NothingNew, statusGroup(null))
    }

    @Test
    fun byStatusTheMostPressingComeFirstAndEmptyGroupsAreLeftOut() {
        val sections = sectionsOf(
            listOf(chat("quiet"), chat("runs", status = RowStatus(running = true)), chat("asks", status = RowStatus(waiting = Waiting.Question))),
            ChatGrouping.Status, (now * 1000).toLong(), epochDayOf = utcDay,
        )
        assertEquals(listOf("NeedsYou" to listOf("asks"), "Running" to listOf("runs"), "NothingNew" to listOf("quiet")), sections.outline())
    }

    @Test
    fun byProfileTheOneActiveLastComesFirst() {
        val sections = sectionsOf(
            listOf(chat("h", now - 500), chat("r", now - 100, research), chat("h2", now - 900)),
            ChatGrouping.Profile, (now * 1000).toLong(), epochDayOf = utcDay,
        )
        assertEquals(listOf(listOf("r"), listOf("h", "h2")), sections.map { it.chats.ids() })
        assertEquals(listOf(research, home), sections.map { it.profile })
    }

    @Test
    fun byProjectOneFoldersChatsAreTogetherWhicheverProfileTheyAreOf() {
        val site = project("p1", "site", "/work/site")
        val same = project("auto-9", "site", "/work/site/")
        val own = project("x", "Plans", null)
        val sections = sectionsOf(
            listOf(
                chat("loose", now - 1), chat("a", now - 10, project = site), chat("b", now - 20, research, project = same),
                chat("mine", now - 30, project = own), chat("theirs", now - 40, research, project = own),
            ),
            ChatGrouping.Project, (now * 1000).toLong(), epochDayOf = utcDay,
        )
        // A project without a folder is only its own profile's. The chats in none come last, however new.
        assertEquals(listOf(listOf("a", "b"), listOf("mine"), listOf("theirs"), listOf("loose")), sections.map { it.chats.ids() })
    }

    @Test
    fun byDateThePinnedComeFirstAndTheRestByDay() {
        val sections = sectionsOf(
            listOf(chat("today"), chat("yesterday", now - DAY), chat("pin", now - 40 * DAY, pinned = true), chat("week", now - 5 * DAY), chat("old", now - 9 * DAY)),
            ChatGrouping.Date, (now * 1000).toLong(), epochDayOf = utcDay,
        )
        assertEquals(
            listOf("pinned" to listOf("pin"), "Today" to listOf("today"), "Yesterday" to listOf("yesterday"), "Previous7Days" to listOf("week"), "Older" to listOf("old")),
            sections.outline(),
        )
        // How many there are of a day isn't known until its older pages are read.
        assertEquals(listOf(1, null, null, null, null), sections.map { it.count })
    }

    @Test
    fun aGroupThatMayHoldMoreThanWasReadDoesntSayHowMany() {
        val chats = listOf(chat("asks", status = RowStatus(waiting = Waiting.Question)), chat("h", now - 10), chat("r", now - 20, research))
        fun counts(by: ChatGrouping) = sectionsOf(chats, by, (now * 1000).toLong(), partlyRead = setOf(research.name), epochDayOf = utcDay).map { it.count }
        // What waits on the user is among the newest, which are always read.
        assertEquals(listOf(1, null), counts(ChatGrouping.Status))
        assertEquals(listOf(2, null), counts(ChatGrouping.Profile))
        assertEquals(listOf<Int?>(null), counts(ChatGrouping.Project))
    }

    @Test
    fun aGroupIsCutShortUnlessThatWouldHideJustOneChat() {
        fun waiting(n: Int) = sectionsOf(
            (1..n).map { chat("c$it", status = RowStatus(waiting = Waiting.Approval)) }, ChatGrouping.Status, (now * 1000).toLong(), epochDayOf = utcDay,
        ).single()
        assertEquals(5, waiting(7).shown(all = false).size)
        assertEquals(6, waiting(6).shown(all = false).size)
        assertEquals(7, waiting(7).shown(all = true).size)
    }

    @Test
    fun rowsKeepTheirPlaceUntilTheirStateChanges() {
        val order = SteadyOrder()
        val a = chat("a", now - 100)
        val b = chat("b", now - 200)
        assertEquals(listOf("a", "b"), order.place(listOf(a, b), ChatSort.Recent).ids())
        // A new message in b doesn't move it from under a finger...
        val busier = b.copy(session = b.session.copy(lastActive = now))
        assertEquals(listOf("a", "b"), order.place(listOf(a, busier), ChatSort.Recent).ids())
        // ...but a turn starting there does.
        assertEquals(listOf("b", "a"), order.place(listOf(a, busier.copy(status = RowStatus(running = true))), ChatSort.Recent).ids())
        // The other orders hold as well: a new title doesn't move a row.
        val renamed = a.copy(session = a.session.copy(title = "z"))
        assertEquals(listOf("a", "b"), order.place(listOf(renamed, b), ChatSort.Title).ids())
    }

    @Test
    fun onlyRowsThatShowKeepTheirPlace() {
        val order = SteadyOrder()
        val a = chat("a", now - 100)
        val old = chat("old", now - 20 * DAY)
        order.keep(order.place(listOf(a, old), ChatSort.Recent).filter { it.session.id == "a" })
        // Out of sight, the old chat has no place to keep: it comes up when it goes on.
        assertEquals(listOf("old", "a"), order.place(listOf(a, old.copy(session = old.session.copy(lastActive = now))), ChatSort.Recent).ids())
    }

    @Test
    fun rowsFromASavedListMoveToWhereTheyAreOnceRead() {
        val order = SteadyOrder()
        val a = chat("a", now - 100)
        val b = chat("b", now - 200)
        order.place(listOf(a, b), ChatSort.Recent, settled = { false })
        val busier = b.copy(session = b.session.copy(lastActive = now))
        assertEquals(listOf("b", "a"), order.place(listOf(a, busier), ChatSort.Recent, settled = { false }).ids())
        assertEquals(listOf("b", "a"), order.place(listOf(a.copy(session = a.session.copy(lastActive = now + 5)), busier), ChatSort.Recent).ids())
    }

    @Test
    fun whatIsCurrentIsTheWeekThePinnedAndTheBusyHoweverQuietTheirProfile() {
        val old = now - 30 * DAY
        val chats = (1..8).map { chat("h$it", now - it) } + (1..5).map { chat("r$it", old - it, research) } + listOf(
            chat("week", now - 7 * DAY + 60, research),
            chat("past", now - 7 * DAY - 60, research),
            chat("pin", old - 100, research, pinned = true),
            chat("runs", old - 100, research, status = RowStatus(running = true)),
            chat("unread", old - 100, research, status = RowStatus(unread = true)),
        )
        val shown = currentChats(chats, (now * 1000).toLong()).ids()
        assertEquals((1..8).map { "h$it" } + listOf("week", "pin", "runs"), shown)
    }

    @Test
    fun belowAnUnreadPageOnlyThePinnedShow() {
        val chats = listOf(chat("new", 300.0), chat("old", 100.0), chat("pin", 50.0, pinned = true))
        assertEquals(listOf("new", "pin"), downTo(200.0, chats).ids())
        assertEquals(chats.ids(), downTo(null, chats).ids())
    }

    @Test
    fun aRowSaysWhereItsChatIsLessWhatItsGroupSays() {
        val site = project("p", "site", "/site")
        val chat = chat("a", profile = research, project = site)
        assertEquals("Research · site", chat.place(ChatGrouping.Status))
        assertEquals("Research · site", chat.place(null))
        assertEquals("Research", chat.place(ChatGrouping.Project))
        assertNull(chat.place(ChatGrouping.Profile))
        // A profile that works in the project of its own name doesn't say it twice.
        assertEquals("Research", chat.copy(project = site.copy(label = "Research")).place(ChatGrouping.Date))
    }

    @Test
    fun searchResultsTakeTurns() {
        assertEquals(listOf("a1", "b1", "a2", "a3"), interleaved(listOf(listOf("a1", "a2", "a3"), listOf("b1"))))
        assertTrue(interleaved(emptyList<List<String>>()).isEmpty())
    }

    @Test
    fun theProfilesComeInTheMenusOrderWithTheHiddenOnesMarked() {
        val hidden = Bot("lab", uiMeta = Json.parseToJsonElement("""{"hermes-bots":{"hidden":true,"title":"The Lab"}}""").jsonObject)
        // Pinned bots come first on the Bots tab. A bot's title is for that tab; elsewhere a profile goes by its own name.
        val bots = listOf(Bot("writing", displayName = "Writing"), Bot("default", isDefault = true), hidden)
        assertEquals(
            listOf(KnownProfile("default"), KnownProfile("lab", hidden = true), KnownProfile("writing", "Writing")),
            knownProfiles(bots),
        )
    }

    private companion object {
        const val DAY = 86_400.0
    }
}
