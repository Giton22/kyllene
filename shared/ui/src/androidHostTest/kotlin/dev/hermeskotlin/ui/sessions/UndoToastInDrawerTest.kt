package dev.hermeskotlin.ui.sessions

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.threads.ThreadsApi
import dev.hermeskotlin.core.threads.ThreadsRepository
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.components.SidebarLayout
import dev.hermeskotlin.designsystem.components.SidebarState
import dev.hermeskotlin.designsystem.components.rememberSidebarState
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A phone, 360dp wide, with the sidebar open as a drawer over the chat, laid out as `Home` in App.kt lays it out: the
 * archive's Undo toast shows in the drawer, above its dock, and the window's copy waits until the drawer closes. It
 * has to keep to the drawer, clear of the dock, and its Undo has to undo without the scrim closing the drawer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
class UndoToastInDrawerTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    private lateinit var sidebar: SidebarState
    private lateinit var scope: CoroutineScope
    private lateinit var vm: SessionsViewModel

    /** The gateway's and the view model's helpers run here; cancelled after each test, so none runs on into the next. */
    private val services = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @After
    fun stopServices() = services.cancel()

    private fun showArchived() {
        vm = viewModel()
        composeRule.setContent {
            sidebar = rememberSidebarState()
            scope = rememberCoroutineScope()
            // As in Home: the drawer over the chat shows the toast (Home's undoToast = drawerOver); the window's otherwise.
            val drawerOver by remember { derivedStateOf { sidebar.drawerOver } }
            HermesTheme(ColorScheme.Light) {
                Box(Modifier.fillMaxSize()) {
                    SidebarLayout(
                        sidebar,
                        sidebar = {
                            Box(Modifier.fillMaxSize().testTag(DRAWER)) {
                                SidebarFrame { footer ->
                                    // The chat list, with room at its end for the floating footer, as SessionsSidebar's.
                                    LazyColumn(
                                        Modifier.fillMaxSize().testTag(LIST),
                                        contentPadding = PaddingValues(bottom = LocalFooterInset.current),
                                    ) {
                                        items(ROWS) { Box(Modifier.fillMaxWidth().height(48.dp).testTag("row-$it")) }
                                    }
                                    SidebarFooterStack(undo = vm.takeIf { drawerOver }) {
                                        // The phone's dock: Chats / Bots / Hub and New chat.
                                        Box(footer.fillMaxWidth().height(86.dp).testTag(DOCK))
                                    }
                                }
                            }
                        },
                        content = { Box(Modifier.fillMaxSize()) },
                    )
                    ArchiveUndoToast(sidebar, viewModel = vm)
                }
            }
            LaunchedEffect(Unit) { sidebar.open() }
        }
        vm.bind(SavedGateway("https://hermes.example.ts.net"))
        // The mock engine answers on another thread; Robolectric's paused main looper has to run to take it in.
        composeRule.waitUntil(30_000) { idleMain(); vm.state.value.sessions.isNotEmpty() }
        composeRule.runOnIdle { vm.toggleArchived(vm.state.value.sessions.first { it.id == "a" }) }
        composeRule.waitUntil(30_000) { idleMain(); vm.state.value.undo != null }
        composeRule.waitForIdle()
        assertTrue(sidebar.isOpen, "the drawer is open")
    }

    private fun idleMain() = Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private val isToast = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)

    private fun toast() = composeRule.onNode(isToast)

    @Test
    fun theUndoToastFitsInsideThePhoneDrawerAboveItsDock() {
        showArchived()
        val drawer = composeRule.onNodeWithTag(DRAWER).getUnclippedBoundsInRoot()
        val dock = composeRule.onNodeWithTag(DOCK).getUnclippedBoundsInRoot()
        composeRule.onAllNodes(isToast).fetchSemanticsNodes().size.let { assertEquals(1, it, "$it toasts shown") }
        val toast = toast().getUnclippedBoundsInRoot()
        assertTrue(
            toast.left >= drawer.left && toast.right <= drawer.right,
            "toast ${toast.left}..${toast.right} sticks out of the drawer ${drawer.left}..${drawer.right}",
        )
        assertTrue(toast.bottom <= dock.top, "toast ends at ${toast.bottom}, over the dock from ${dock.top}")
    }

    @Test
    fun theListsLastChatScrollsOutFromUnderTheToast() {
        showArchived()
        composeRule.onNodeWithTag(LIST).performScrollToIndex(ROWS - 1)
        composeRule.waitForIdle()
        val last = composeRule.onNodeWithTag("row-${ROWS - 1}").getUnclippedBoundsInRoot()
        val toast = toast().getUnclippedBoundsInRoot()
        assertTrue(last.bottom <= toast.top, "the last chat ends at ${last.bottom}, under the toast from ${toast.top}")
    }

    @Test
    fun undoInTheDrawerUndoesAndTheDrawerStaysOpen() {
        showArchived()
        composeRule.onNodeWithText("Undo").performClick()
        composeRule.waitForIdle()
        assertTrue(sidebar.isOpen, "the drawer closed: the tap went to the scrim")
        assertNull(vm.state.value.undo, "nothing was undone")
        assertEquals(listOf("a", "b"), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun aTapOnTheToastsEndNeitherClosesTheDrawerNorMissesTheUndo() {
        showArchived()
        toast().performTouchInput { click(Offset(width - 8.dp.toPx(), centerY)) }
        composeRule.waitForIdle()
        assertTrue(sidebar.isOpen, "the drawer closed: the tap went to the scrim")
        assertNull(vm.state.value.undo, "nothing was undone")
        assertEquals(listOf("a", "b"), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun withTheDrawerClosedTheToastIsTheWindowsAgain() {
        showArchived()
        composeRule.runOnIdle { scope.launch { sidebar.close() } }
        composeRule.waitForIdle()
        assertTrue(!sidebar.isOpen, "the drawer is closed")
        composeRule.onAllNodes(isToast).fetchSemanticsNodes().size.let { assertEquals(1, it, "$it toasts shown") }
        // Across the bottom of the window, as before: wider than the drawer was.
        val toast = toast().getUnclippedBoundsInRoot()
        assertTrue(toast.right > 320.dp, "toast ${toast.left}..${toast.right} isn't the window's")
    }

    private fun viewModel(): SessionsViewModel {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/api/sessions" ->
                    respond("""{"sessions":[{"id":"a","title":"Alpha"},{"id":"b","title":"Beta"}],"total":2}""", HttpStatusCode.OK, json)
                request.url.encodedPath.startsWith("/api/profiles") ->
                    respond("""{"profiles":[{"name":"default","is_default":true}],"current":"default"}""", HttpStatusCode.OK, json)
                request.url.encodedPath.endsWith("/mutation-snapshot") -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, json)
                request.method == HttpMethod.Patch -> respond("{}", HttpStatusCode.OK, json)
                else -> respond("""{"display_name":"Me"}""", HttpStatusCode.OK, json)
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(engine, cookies)
        val auth = AuthApi(client, cookies)
        val scope = services
        val connection = GatewayConnection(auth, { _, _ -> error("not connecting in tests") }, scope)
        val attention = AttentionTracker(connection, ChatHost(connection, SessionsApi(client), scope), ActiveSessions(connection, scope), scope)
        return SessionsViewModel(
            SessionsApi(client), auth, connection, LastChatStore(InMemoryKeyValueStore()), ProfilesApi(client),
            attention, SeenStore(InMemoryKeyValueStore()) { 0.0 }, DraftStore(InMemoryKeyValueStore()), ProjectsApi(connection, client),
            ThreadsRepository(ThreadsApi(connection), SessionsApi(client), ProfilesApi(client)),
            null,
            MediaApi(client),
        )
    }

    private class RegisterHostActivity : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                base.evaluate()
            }
        }
    }

    private companion object {
        const val DRAWER = "drawer"
        const val DOCK = "dock"
        const val LIST = "list"
        const val ROWS = 30
    }
}
