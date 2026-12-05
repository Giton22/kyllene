package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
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
