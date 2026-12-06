package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.AgentScreen
import dev.hermeskotlin.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies Android A2UI surface rendering, message ingestion, incremental updates,
 * validation, and outbound event forwarding on a2ui 1.0.0-alpha03.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
class AgentScreenSurfaceTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun rendersSurfaceAndForwardsOutboundActionWithFormData() {
        val screen = formScreen(surfaceId = "form-surface")
        val answers = CopyOnWriteArrayList<Pair<String, JsonElement>>()
        val errors = CopyOnWriteArrayList<Pair<String, String>>()
        val rendered = CopyOnWriteArrayList<Set<String>>()

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-form-tap",
                    screen = screen,
                    live = true,
                    takesTaps = true,
                    onAnswer = { id, payload -> answers += id to payload },
                    onFail = { id, msg -> errors += id to msg },
                    onRendered = { ids -> rendered += ids },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Confirm choice")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasText("Confirm choice")).assertIsDisplayed()
        composeRule.waitUntil(WAIT_MS) { rendered.any { "form-surface" in it } }

        composeRule.onNode(hasSetTextAction()).performTextInput("Ada")
        composeRule.onNode(hasText("Submit") and hasClickAction()).performClick()

        composeRule.waitUntil(WAIT_MS) { answers.isNotEmpty() }
        assertTrue(errors.isEmpty(), "unexpected draw errors: $errors")

        val (surfaceId, payload) = answers.single()
        assertEquals("form-surface", surfaceId)
        val obj = payload as JsonObject
        assertEquals("form_submitted", (obj["event"] as? JsonPrimitive)?.contentOrNull)
        assertEquals("form-surface", (obj["surface_id"] as? JsonPrimitive)?.contentOrNull)
        assertEquals("submit_button", (obj["component_id"] as? JsonPrimitive)?.contentOrNull)
        val context = obj["context"] as? JsonObject
        assertEquals("Ada", (context?.get("name") as? JsonPrimitive)?.contentOrNull)
        val data = obj["data"] as? JsonObject
        assertEquals("Ada", (data?.get("name") as? JsonPrimitive)?.contentOrNull)
    }

    @Test
    fun ignoresTapsWhenTakesTapsIsFalse() {
        val screen = twoButtonScreen(surfaceId = "quiet-surface")
        var takesTaps by mutableStateOf(false)
        var live by mutableStateOf(false)
        val answers = CopyOnWriteArrayList<Pair<String, JsonElement>>()

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-quiet-tap",
                    screen = screen,
                    live = live,
                    takesTaps = takesTaps,
                    onAnswer = { id, payload -> answers += id to payload },
                    onFail = { _, _ -> },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Blocked action")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasText("Blocked action") and hasClickAction()).performClick()
        composeRule.waitForIdle()

        // Enable taps and trigger a second button on the same surface so the actor's FIFO queue
        // drains any stray event from the blocked click before the allowed click arrives.
        composeRule.runOnIdle {
            live = true
            takesTaps = true
        }
        composeRule.onNode(hasText("Allowed action") and hasClickAction()).performClick()
        composeRule.waitUntil(WAIT_MS) { answers.isNotEmpty() }

        val (surfaceId, payload) = answers.single()
        assertEquals("quiet-surface", surfaceId)
        val obj = payload as JsonObject
        assertEquals("allowed_click", (obj["event"] as? JsonPrimitive)?.contentOrNull)
    }

    @Test
    fun blocksSemanticsActionsAndOpenUrlWhenTakesTapsIsFalse() {
        val screen = actionsAndUrlScreen(surfaceId = "quiet-semantics-surface", url = "https://example.com/quiet")
        var takesTaps by mutableStateOf(false)
        var live by mutableStateOf(false)
        val answers = CopyOnWriteArrayList<Pair<String, JsonElement>>()
        val errors = CopyOnWriteArrayList<Pair<String, String>>()
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        // Drain any prior activities before asserting.
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-quiet-semantics",
                    screen = screen,
                    live = live,
                    takesTaps = takesTaps,
                    onAnswer = { id, payload -> answers += id to payload },
                    onFail = { id, msg -> errors += id to msg },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Blocked action")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasText("Open link")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(errors.isEmpty(), "unexpected draw errors: $errors")

        // Invoke both pointer clicks and TalkBack/semantics OnClick while takesTaps is false.
        composeRule.onNode(hasText("Blocked action") and hasClickAction()).performClick()
        composeRule.onNode(hasText("Blocked action") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNode(hasText("Open link") and hasClickAction()).performClick()
        composeRule.onNode(hasText("Open link") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()

        assertTrue(answers.isEmpty(), "expected no outbound answers while takesTaps is false, got $answers")
        assertNull(shadowApp.nextStartedActivity, "expected openUrl to be blocked while takesTaps is false")

        // Flip to interactive on the same surface and fire an allowed event to flush the actor queue.
        composeRule.runOnIdle {
            live = true
            takesTaps = true
        }
        composeRule.onNode(hasText("Allowed action") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MS) { answers.isNotEmpty() }

        val (surfaceId, payload) = answers.single()
        assertEquals("quiet-semantics-surface", surfaceId)
        val obj = payload as JsonObject
        assertEquals("allowed_click", (obj["event"] as? JsonPrimitive)?.contentOrNull)
        assertNull(shadowApp.nextStartedActivity, "blocked openUrl must not fire after re-enabling taps")

        // Local openUrl works normally once takesTaps is true.
        composeRule.onNode(hasText("Open link") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MS) { shadowApp.peekNextStartedActivity() != null }
        val opened = shadowApp.nextStartedActivity
        assertNotNull(opened)
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://example.com/quiet", opened.dataString)
    }

    @Test
    fun togglingTakesTapsUpdatesInterceptionWithoutLosingSurfaceState() {
        val screen = formAndUrlScreen(surfaceId = "toggle-surface", url = "https://example.com/toggle")
        var takesTaps by mutableStateOf(true)
        var live by mutableStateOf(true)
        val answers = CopyOnWriteArrayList<Pair<String, JsonElement>>()
        val errors = CopyOnWriteArrayList<Pair<String, String>>()
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-toggle-taps",
                    screen = screen,
                    live = live,
                    takesTaps = takesTaps,
                    onAnswer = { id, payload -> answers += id to payload },
                    onFail = { id, msg -> errors += id to msg },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Submit")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasText("Open link")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(errors.isEmpty(), "unexpected draw errors: $errors")

        composeRule.onNode(hasSetTextAction()).performTextInput("Ada")
        composeRule.onNode(hasText("Submit") and hasClickAction()).performClick()
        composeRule.waitUntil(WAIT_MS) { answers.isNotEmpty() }
        val firstPayload = answers.single().second as JsonObject
        assertEquals("Ada", ((firstPayload["data"] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull)
        answers.clear()

        // Move the card into quiet/history mode without changing key or screen.
        composeRule.runOnIdle {
            live = false
            takesTaps = false
        }
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Ada")).assertIsDisplayed()

        composeRule.onNode(hasText("Submit") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNode(hasText("Open link") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()

        // Re-enable taps and fire a distinct action to flush the actor queue and verify state persisted.
        composeRule.runOnIdle {
            live = true
            takesTaps = true
        }
        composeRule.onNode(hasText("Confirm") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MS) { answers.isNotEmpty() }

        val (surfaceId, payload) = answers.single()
        assertEquals("toggle-surface", surfaceId)
        val obj = payload as JsonObject
        assertEquals("confirm_click", (obj["event"] as? JsonPrimitive)?.contentOrNull)
        assertEquals("Ada", ((obj["data"] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull)
        assertNull(shadowApp.nextStartedActivity, "openUrl invoked while quiet must not execute")

        // Local openUrl also works again after toggling true -> false -> true.
        composeRule.onNode(hasText("Open link") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MS) { shadowApp.peekNextStartedActivity() != null }
        val opened = shadowApp.nextStartedActivity
        assertNotNull(opened)
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://example.com/toggle", opened.dataString)
    }

    @Test
    fun preservesSurfaceAndBlocksActionsAcrossLoadingToSuccess() {
        val fullScreen = actionsAndUrlScreen(surfaceId = "loading-transition-surface", url = "https://example.com/loaded")
        var screen by mutableStateOf(fullScreen.copy(messages = listOf(fullScreen.messages.first())))
        var takesTaps by mutableStateOf(false)
        var live by mutableStateOf(false)
        val answers = CopyOnWriteArrayList<Pair<String, JsonElement>>()
        val errors = CopyOnWriteArrayList<Pair<String, String>>()
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-loading-transition",
                    screen = screen,
                    live = live,
                    takesTaps = takesTaps,
                    onAnswer = { id, payload -> answers += id to payload },
                    onFail = { id, msg -> errors += id to msg },
                )
            }
        }

        // Wait until createSurface has mounted A2uiSurface in its Loading state (rootScope == null).
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Pause the Compose clock before updateComponents arrives so AnimatedContent stays mid-crossfade
        // if A2uiSurface is preserved instead of unmounted/remounted when rootScope becomes non-null.
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.runOnUiThread {
                screen = fullScreen
            }
            val deadline = System.currentTimeMillis() + WAIT_MS
            while (
                System.currentTimeMillis() < deadline &&
                composeRule.onAllNodes(hasText("Blocked action")).fetchSemanticsNodes().isEmpty()
            ) {
                composeRule.mainClock.advanceTimeByFrame()
                Thread.sleep(10)
            }
            assertTrue(
                composeRule.onAllNodes(hasText("Blocked action")).fetchSemanticsNodes().isNotEmpty(),
                "expected surface content to render after updateComponents",
            )
            assertTrue(
                composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
                    .fetchSemanticsNodes().isNotEmpty(),
                "expected A2uiSurface AnimatedContent to stay mounted and crossfade from Loading instead of remounting",
            )
        } finally {
            composeRule.mainClock.autoAdvance = true
        }

        composeRule.waitForIdle()
        assertTrue(errors.isEmpty(), "unexpected draw errors: $errors")

        // After Loading -> Success, action interception must be active while takesTaps is false.
        composeRule.onNode(hasText("Blocked action") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNode(hasText("Open link") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertTrue(answers.isEmpty(), "expected blocked action not to emit while quiet, got $answers")
        assertNull(shadowApp.nextStartedActivity, "expected openUrl to stay blocked while quiet")

        // Enabling taps lets subsequent events and openUrl through without replaying blocked clicks.
        composeRule.runOnIdle {
            live = true
            takesTaps = true
        }
        composeRule.onNode(hasText("Allowed action") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MS) { answers.isNotEmpty() }
        val (surfaceId, payload) = answers.single()
        assertEquals("loading-transition-surface", surfaceId)
        assertEquals("allowed_click", ((payload as JsonObject)["event"] as? JsonPrimitive)?.contentOrNull)
        assertNull(shadowApp.nextStartedActivity, "blocked openUrl must not fire after re-enabling taps")

        composeRule.onNode(hasText("Open link") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MS) { shadowApp.peekNextStartedActivity() != null }
        val opened = shadowApp.nextStartedActivity
        assertNotNull(opened)
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://example.com/loaded", opened.dataString)
    }

    @Test
    fun appliesIncrementalMessagesUnderSameKey() {
        var screen by mutableStateOf(buttonScreen(surfaceId = "update-surface", label = "Step one"))

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-incremental-update",
                    screen = screen,
                    live = true,
                    takesTaps = true,
                    onAnswer = { _, _ -> },
                    onFail = { _, _ -> },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Step one")).fetchSemanticsNodes().isNotEmpty()
        }

        val updatedLabel = """
            {
              "version": "v0.9",
              "updateComponents": {
                "surfaceId": "update-surface",
                "components": [
                  {"id": "button_label", "component": "Text", "text": "Step two"}
                ]
              }
            }
        """.trimIndent()
        composeRule.runOnIdle {
            screen = screen.copy(messages = screen.messages + updatedLabel)
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Step two")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasText("Step two")).assertIsDisplayed()
    }

    @Test
    fun reportsClosedSurfaceWhenDeleted() {
        var screen by mutableStateOf(buttonScreen(surfaceId = "closed-surface", label = "Temporary"))
        var revision by mutableStateOf("v1")
        val rendered = CopyOnWriteArrayList<Set<String>>()

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-deleted-surface",
                    screen = screen,
                    live = true,
                    takesTaps = true,
                    revision = revision,
                    onAnswer = { _, _ -> },
                    onFail = { _, _ -> },
                    onRendered = { rendered += it },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Temporary")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasText("Temporary")).assertIsDisplayed()
        composeRule.waitUntil(WAIT_MS) { rendered.any { "closed-surface" in it } }
        rendered.clear()

        val deleteMessage = """{"version":"v0.9","deleteSurface":{"surfaceId":"closed-surface"}}"""
        composeRule.runOnIdle {
            screen = screen.copy(messages = screen.messages + deleteMessage, wait = false)
            revision = "v2"
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("The agent closed this screen.")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasText("Temporary")).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNode(hasText("The agent closed this screen.")).assertIsDisplayed()
        composeRule.waitUntil(WAIT_MS) { rendered.any { "closed-surface" in it } }
    }

    @Test
    fun agentScreenProblemAcceptsValidScreenAndRejectsBrokenOnes() {
        runBlocking {
            val context = RuntimeEnvironment.getApplication()

            assertNull(agentScreenProblem(context, buttonScreen(surfaceId = "valid-surface", label = "Go")))

            val malformed = AgentScreen(
                messages = listOf("""{"notA2ui":true}"""),
                surfaceIds = setOf("bad-parse"),
                wait = true,
            )
            val parseProblem = agentScreenProblem(context, malformed)
            assertNotNull(parseProblem)
            assertTrue("isn't A2UI" in parseProblem, parseProblem)

            val unknownCatalog = AgentScreen(
                messages = listOf(
                    """{"version":"v0.9","createSurface":{"surfaceId":"bad-cat","catalogId":"https://example.invalid/unknown.json"}}""",
                ),
                surfaceIds = setOf("bad-cat"),
                wait = true,
            )
            val catalogProblem = agentScreenProblem(context, unknownCatalog)
            assertNotNull(catalogProblem, "expected error for unknown catalogId")
        }
    }

    private fun buttonScreen(surfaceId: String, label: String): AgentScreen = AgentScreen(
        messages = listOf(
            """
            {
              "version": "v0.9",
              "createSurface": {
                "surfaceId": "$surfaceId",
                "catalogId": "$BASIC_CATALOG_ID"
              }
            }
            """.trimIndent(),
            """
            {
              "version": "v0.9",
              "updateComponents": {
                "surfaceId": "$surfaceId",
                "components": [
                  {"id": "root", "component": "Column", "children": ["action_button"]},
                  {
                    "id": "action_button",
                    "component": "Button",
                    "child": "button_label",
                    "variant": "primary",
                    "action": {"event": {"name": "button_clicked", "context": {}}}
                  },
                  {"id": "button_label", "component": "Text", "text": "$label"}
                ]
              }
            }
            """.trimIndent(),
        ),
        surfaceIds = setOf(surfaceId),
        wait = true,
    )

    private fun formScreen(surfaceId: String): AgentScreen = AgentScreen(
        messages = listOf(
            """
            {
              "version": "v0.9",
              "createSurface": {
                "surfaceId": "$surfaceId",
                "catalogId": "$BASIC_CATALOG_ID",
                "sendDataModel": true
              }
            }
            """.trimIndent(),
            """
            {
              "version": "v0.9",
              "updateComponents": {
                "surfaceId": "$surfaceId",
                "components": [
                  {"id": "root", "component": "Column", "children": ["heading", "name_field", "submit_button"]},
                  {"id": "heading", "component": "Text", "text": "Confirm choice", "variant": "h3"},
                  {"id": "name_field", "component": "TextField", "label": "Name", "value": {"path": "/name"}, "variant": "shortText"},
                  {
                    "id": "submit_button",
                    "component": "Button",
                    "child": "submit_label",
                    "variant": "primary",
                    "action": {
                      "event": {
                        "name": "form_submitted",
                        "context": {"name": {"path": "/name"}}
                      }
                    }
                  },
                  {"id": "submit_label", "component": "Text", "text": "Submit"}
                ]
              }
            }
            """.trimIndent(),
        ),
        surfaceIds = setOf(surfaceId),
        wait = true,
    )

    private fun twoButtonScreen(surfaceId: String): AgentScreen = AgentScreen(
        messages = listOf(
            """
            {
              "version": "v0.9",
              "createSurface": {
                "surfaceId": "$surfaceId",
                "catalogId": "$BASIC_CATALOG_ID"
              }
            }
            """.trimIndent(),
            """
            {
              "version": "v0.9",
              "updateComponents": {
                "surfaceId": "$surfaceId",
                "components": [
                  {"id": "root", "component": "Column", "children": ["blocked_button", "allowed_button"]},
                  {
                    "id": "blocked_button",
                    "component": "Button",
                    "child": "blocked_label",
                    "variant": "primary",
                    "action": {"event": {"name": "blocked_click", "context": {}}}
                  },
                  {"id": "blocked_label", "component": "Text", "text": "Blocked action"},
                  {
                    "id": "allowed_button",
                    "component": "Button",
                    "child": "allowed_label",
                    "variant": "primary",
                    "action": {"event": {"name": "allowed_click", "context": {}}}
                  },
                  {"id": "allowed_label", "component": "Text", "text": "Allowed action"}
                ]
              }
            }
            """.trimIndent(),
        ),
        surfaceIds = setOf(surfaceId),
        wait = true,
    )

    private fun actionsAndUrlScreen(surfaceId: String, url: String): AgentScreen = AgentScreen(
        messages = listOf(
            """
            {
              "version": "v0.9",
              "createSurface": {
                "surfaceId": "$surfaceId",
                "catalogId": "$BASIC_CATALOG_ID"
              }
            }
            """.trimIndent(),
            """
            {
              "version": "v0.9",
              "updateComponents": {
                "surfaceId": "$surfaceId",
                "components": [
                  {"id": "root", "component": "Column", "children": ["blocked_button", "url_button", "allowed_button"]},
                  {
                    "id": "blocked_button",
                    "component": "Button",
                    "child": "blocked_label",
                    "variant": "primary",
                    "action": {"event": {"name": "blocked_click", "context": {}}}
                  },
                  {"id": "blocked_label", "component": "Text", "text": "Blocked action"},
                  {
                    "id": "url_button",
                    "component": "Button",
                    "child": "url_label",
                    "variant": "default",
                    "action": {"functionCall": {"call": "openUrl", "args": {"url": "$url"}}}
                  },
                  {"id": "url_label", "component": "Text", "text": "Open link"},
                  {
                    "id": "allowed_button",
                    "component": "Button",
                    "child": "allowed_label",
                    "variant": "primary",
                    "action": {"event": {"name": "allowed_click", "context": {}}}
                  },
                  {"id": "allowed_label", "component": "Text", "text": "Allowed action"}
                ]
              }
            }
            """.trimIndent(),
        ),
        surfaceIds = setOf(surfaceId),
        wait = true,
    )

    private fun formAndUrlScreen(surfaceId: String, url: String): AgentScreen = AgentScreen(
        messages = listOf(
            """
            {
              "version": "v0.9",
              "createSurface": {
                "surfaceId": "$surfaceId",
                "catalogId": "$BASIC_CATALOG_ID",
                "sendDataModel": true
              }
            }
            """.trimIndent(),
            """
            {
              "version": "v0.9",
              "updateComponents": {
                "surfaceId": "$surfaceId",
                "components": [
                  {"id": "root", "component": "Column", "children": ["name_field", "submit_button", "url_button", "confirm_button"]},
                  {"id": "name_field", "component": "TextField", "label": "Name", "value": {"path": "/name"}, "variant": "shortText"},
                  {
                    "id": "submit_button",
                    "component": "Button",
                    "child": "submit_label",
                    "variant": "primary",
                    "action": {"event": {"name": "form_submitted", "context": {"name": {"path": "/name"}}}}
                  },
                  {"id": "submit_label", "component": "Text", "text": "Submit"},
                  {
                    "id": "url_button",
                    "component": "Button",
                    "child": "url_label",
                    "variant": "default",
                    "action": {"functionCall": {"call": "openUrl", "args": {"url": "$url"}}}
                  },
                  {"id": "url_label", "component": "Text", "text": "Open link"},
                  {
                    "id": "confirm_button",
                    "component": "Button",
                    "child": "confirm_label",
                    "variant": "primary",
                    "action": {"event": {"name": "confirm_click", "context": {}}}
                  },
                  {"id": "confirm_label", "component": "Text", "text": "Confirm"}
                ]
              }
            }
            """.trimIndent(),
        ),
        surfaceIds = setOf(surfaceId),
        wait = true,
    )

    private class RegisterHostActivity : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                try {
                    base.evaluate()
                } finally {
                    clearDrawnScreens()
                }
            }
        }
    }

    private companion object {
        const val BASIC_CATALOG_ID = "https://a2ui.org/specification/v0_9/catalogs/basic/catalog.json"
        const val WAIT_MS = 5_000L
    }
}
