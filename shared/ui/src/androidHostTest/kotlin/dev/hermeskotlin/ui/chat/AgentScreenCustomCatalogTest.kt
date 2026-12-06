package dev.hermeskotlin.ui.chat

import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.model.catalog.toSchema
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.AgentScreen
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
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
 * Verifies Kyllene's custom A2UI catalog components (CodeBlock, DiffCard, QuickApproval),
 * catalog JSON Schema export, and quiet-card action interception on a2ui 1.0.0-alpha03.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
class AgentScreenCustomCatalogTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun exportsCatalogJsonSchemaWithMetadataAndCustomComponentDefinitions() {
        val context = RuntimeEnvironment.getApplication()
        val catalog = kylleneA2uiCatalog(context)
        val schemaJson = kylleneA2uiCatalogSchemaJson(context)
        val root = HermesJson.parseToJsonElement(schemaJson).jsonObject

        assertEquals(A2uiBasicCatalogV1.CatalogId, (root["catalogId"] as? JsonPrimitive)?.contentOrNull)
        val title = (root["title"] as? JsonPrimitive)?.contentOrNull
        val description = (root["description"] as? JsonPrimitive)?.contentOrNull
        assertNotNull(title)
        assertNotNull(description)
        assertTrue(title.isNotBlank(), "catalog title should not be blank")
        assertTrue(description.isNotBlank(), "catalog description should not be blank")
        assertEquals(title, catalog.title)
        assertEquals(description, catalog.description)

        val components = root["components"]?.jsonObject
        assertNotNull(components, "expected components map in exported schema")
        listOf("CodeBlock", "DiffCard", "QuickApproval", "Text", "Button").forEach { name ->
            assertNotNull(components[name], "expected $name schema definition in catalog")
        }

        val codeBlockSchema = catalog.componentDefinitions["CodeBlock"]?.toSchema()?.toJsonElement()?.jsonObject
        val diffCardSchema = catalog.componentDefinitions["DiffCard"]?.toSchema()?.toJsonElement()?.jsonObject
        val quickApprovalSchema = catalog.componentDefinitions["QuickApproval"]?.toSchema()?.toJsonElement()?.jsonObject
        assertNotNull(codeBlockSchema)
        assertNotNull(diffCardSchema)
        assertNotNull(quickApprovalSchema)

        assertTrue("code" in requiredKeys(codeBlockSchema), "CodeBlock schema must require code: $codeBlockSchema")
        assertTrue("diff" in requiredKeys(diffCardSchema), "DiffCard schema must require diff: $diffCardSchema")
        val approvalRequired = requiredKeys(quickApprovalSchema)
        assertTrue(
            setOf("title", "approveAction", "denyAction").all { it in approvalRequired },
            "QuickApproval schema must require title, approveAction, denyAction: $quickApprovalSchema",
        )
    }

    @Test
    fun rendersCodeBlockWithHeaderAndHandlesOmittedOptionalFields() {
        val screen = codeBlockScreen(surfaceId = "code-surface")
        val errors = CopyOnWriteArrayList<Pair<String, String>>()

        runBlocking {
            assertNull(agentScreenProblem(RuntimeEnvironment.getApplication(), screen))
        }

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-code-block",
                    screen = screen,
                    live = true,
                    takesTaps = true,
                    onAnswer = { _, _ -> },
                    onFail = { id, msg -> errors += id to msg },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Greeting.kt")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasText("script.sh")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasText("echo ready")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(errors.isEmpty(), "unexpected draw errors: $errors")
        composeRule.onNode(hasText("Greeting.kt")).assertIsDisplayed()
        composeRule.onNode(hasText("kotlin")).assertIsDisplayed()
        composeRule.onNode(hasText("fun greet() = \"hi\"")).assertIsDisplayed()
        composeRule.onNode(hasText("script.sh")).assertIsDisplayed()
        composeRule.onNode(hasText("echo file")).assertIsDisplayed()
        composeRule.onNode(hasText("code")).assertIsDisplayed()
        composeRule.onNode(hasText("echo ready")).assertIsDisplayed()

        // Tapping Copy places the snippet onto the Android clipboard and updates the pill label.
        composeRule.onAllNodes(hasText("Copy") and hasClickAction())[0].performClick()
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Copied")).fetchSemanticsNodes().isNotEmpty()
        }
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("fun greet() = \"hi\"", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun waitsSafelyWhenRequiredDynamicBindingArrivesLater() {
        val base = AgentScreen(
            messages = listOf(
                """{"version":"v0.9","createSurface":{"surfaceId":"late-code","catalogId":"${A2uiBasicCatalogV1.CatalogId}"}}""",
                """
                {
                  "version": "v0.9",
                  "updateComponents": {
                    "surfaceId": "late-code",
                    "components": [
                      {"id": "root", "component": "Column", "children": ["bound_code"]},
                      {"id": "bound_code", "component": "CodeBlock", "language": "kotlin", "code": {"path": "/snippet"}}
                    ]
                  }
                }
                """.trimIndent(),
            ),
            surfaceIds = setOf("late-code"),
            wait = true,
        )
        var screen by mutableStateOf(base)
        val errors = CopyOnWriteArrayList<Pair<String, String>>()

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-late-code",
                    screen = screen,
                    live = true,
                    takesTaps = true,
                    onAnswer = { _, _ -> },
                    onFail = { id, msg -> errors += id to msg },
                )
            }
        }
        composeRule.waitForIdle()
        assertTrue(errors.isEmpty(), "missing dynamic binding should not fail surface: $errors")

        val dataUpdate = """{"version":"v0.9","updateDataModel":{"surfaceId":"late-code","path":"/snippet","value":"val ready = true"}}"""
        composeRule.runOnIdle { screen = screen.copy(messages = screen.messages + dataUpdate) }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("val ready = true")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasText("val ready = true")).assertIsDisplayed()
        assertTrue(errors.isEmpty(), "unexpected draw errors after data update: $errors")
    }

    @Test
    fun rendersDiffCardWithHeaderCountsAndHandlesOmittedOptionalFields() {
        val screen = diffCardScreen(surfaceId = "diff-surface")
        val errors = CopyOnWriteArrayList<Pair<String, String>>()

        runBlocking {
            assertNull(agentScreenProblem(RuntimeEnvironment.getApplication(), screen))
        }

        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                AgentScreenSurface(
                    key = "a2ui-diff-card",
                    screen = screen,
                    live = true,
                    takesTaps = true,
                    onAnswer = { _, _ -> },
                    onFail = { id, msg -> errors += id to msg },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("src/Sample.kt")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasText("+val compact = true")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(errors.isEmpty(), "unexpected draw errors: $errors")
        composeRule.onNode(hasText("src/Sample.kt")).assertIsDisplayed()
        composeRule.onNode(hasText("Rename helper")).assertIsDisplayed()
        composeRule.onNode(hasText("+2")).assertIsDisplayed()
        composeRule.onNode(hasText("-1")).assertIsDisplayed()
        composeRule.onNode(hasText("@@ -1,2 +1,3 @@")).assertIsDisplayed()
        composeRule.onNode(hasText("-val oldValue = 1")).assertIsDisplayed()
        composeRule.onNode(hasText("+val newValue = 2")).assertIsDisplayed()
        composeRule.onNode(hasText("Diff")).assertIsDisplayed()
        composeRule.onNode(hasText("+val compact = true")).assertIsDisplayed()
    }

    @Test
    fun quickApprovalDispatchesApproveAndDenyWhenInteractive() {
        val screen = quickApprovalScreen(surfaceId = "approval-live")
        val answers = CopyOnWriteArrayList<Pair<String, JsonElement>>()
        val errors = CopyOnWriteArrayList<Pair<String, String>>()

        runBlocking {
            assertNull(agentScreenProblem(RuntimeEnvironment.getApplication(), screen))
        }

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-quick-approval-live",
                    screen = screen,
                    live = true,
                    takesTaps = true,
                    onAnswer = { id, payload -> answers += id to payload },
                    onFail = { id, msg -> errors += id to msg },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Apply formatting update?")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(errors.isEmpty(), "unexpected draw errors: $errors")
        composeRule.onNode(hasText("Updates 1 sample file.")).assertIsDisplayed()

        composeRule.onNode(hasText("Approve") and hasClickAction()).performClick()
        composeRule.waitUntil(WAIT_MS) { answers.size == 1 }
        val (approveSurface, approvePayload) = answers[0]
        assertEquals("approval-live", approveSurface)
        val approveObj = approvePayload as JsonObject
        assertEquals("approval_granted", (approveObj["event"] as? JsonPrimitive)?.contentOrNull)
        assertEquals("approval_card", (approveObj["component_id"] as? JsonPrimitive)?.contentOrNull)
        assertEquals("ok", ((approveObj["context"] as? JsonObject)?.get("decision") as? JsonPrimitive)?.contentOrNull)

        composeRule.onNode(hasText("Deny") and hasClickAction()).performClick()
        composeRule.waitUntil(WAIT_MS) { answers.size == 2 }
        val (denySurface, denyPayload) = answers[1]
        assertEquals("approval-live", denySurface)
        val denyObj = denyPayload as JsonObject
        assertEquals("approval_denied", (denyObj["event"] as? JsonPrimitive)?.contentOrNull)
        assertEquals("approval_card", (denyObj["component_id"] as? JsonPrimitive)?.contentOrNull)
        assertEquals("no", ((denyObj["context"] as? JsonObject)?.get("decision") as? JsonPrimitive)?.contentOrNull)
    }

    @Test
    fun quickApprovalBlocksPointerAndSemanticsClicksWhenQuiet() {
        val screen = quickApprovalScreen(
            surfaceId = "approval-quiet",
            approveLabel = "Allow change",
            denyLabel = "Skip change",
        )
        var takesTaps by mutableStateOf(false)
        var live by mutableStateOf(false)
        val answers = CopyOnWriteArrayList<Pair<String, JsonElement>>()
        val errors = CopyOnWriteArrayList<Pair<String, String>>()

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-quick-approval-quiet",
                    screen = screen,
                    live = live,
                    takesTaps = takesTaps,
                    onAnswer = { id, payload -> answers += id to payload },
                    onFail = { id, msg -> errors += id to msg },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Allow change")).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodes(hasText("Skip change")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(errors.isEmpty(), "unexpected draw errors: $errors")

        composeRule.onNode(hasText("Allow change") and hasClickAction()).performClick()
        composeRule.onNode(hasText("Allow change") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNode(hasText("Skip change") and hasClickAction()).performClick()
        composeRule.onNode(hasText("Skip change") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertTrue(answers.isEmpty(), "expected no outbound answers while takesTaps is false, got $answers")

        // Flip to interactive and fire Deny via semantics to flush the processor queue and ensure blocked clicks stay dropped.
        composeRule.runOnIdle {
            live = true
            takesTaps = true
        }
        composeRule.onNode(hasText("Skip change") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MS) { answers.isNotEmpty() }

        val (surfaceId, payload) = answers.single()
        assertEquals("approval-quiet", surfaceId)
        assertEquals("approval_denied", ((payload as JsonObject)["event"] as? JsonPrimitive)?.contentOrNull)
    }

    @Test
    fun quickApprovalBlocksLocalFunctionCallWhenQuiet() {
        val screen = AgentScreen(
            messages = listOf(
                """{"version":"v0.9","createSurface":{"surfaceId":"approval-url","catalogId":"${A2uiBasicCatalogV1.CatalogId}"}}""",
                """
                {
                  "version": "v0.9",
                  "updateComponents": {
                    "surfaceId": "approval-url",
                    "components": [
                      {"id": "root", "component": "Column", "children": ["approval_card"]},
                      {
                        "id": "approval_card",
                        "component": "QuickApproval",
                        "title": "Open release notes?",
                        "summary": "Opens the documentation page.",
                        "approveLabel": "Open docs",
                        "denyLabel": "Dismiss",
                        "approveAction": {"functionCall": {"call": "openUrl", "args": {"url": "https://example.com/docs"}}},
                        "denyAction": {"event": {"name": "dismiss_docs", "context": {}}}
                      }
                    ]
                  }
                }
                """.trimIndent(),
            ),
            surfaceIds = setOf("approval-url"),
            wait = true,
        )
        var takesTaps by mutableStateOf(false)
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        while (shadowApp.nextStartedActivity != null) {
            // drain
        }

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                AgentScreenSurface(
                    key = "a2ui-quick-approval-url",
                    screen = screen,
                    live = takesTaps,
                    takesTaps = takesTaps,
                    onAnswer = { _, _ -> },
                    onFail = { _, _ -> },
                )
            }
        }

        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasText("Open docs")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasText("Opens the documentation page.")).assertIsDisplayed()

        composeRule.onNode(hasText("Open docs") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertNull(shadowApp.nextStartedActivity, "expected QuickApproval openUrl to be blocked while quiet")

        composeRule.runOnIdle { takesTaps = true }
        composeRule.onNode(hasText("Open docs") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(WAIT_MS) { shadowApp.peekNextStartedActivity() != null }
        val opened = shadowApp.nextStartedActivity
        assertNotNull(opened)
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://example.com/docs", opened.dataString)
    }

    private fun requiredKeys(schema: JsonObject): Set<String> = buildSet {
        fun collect(node: JsonObject) {
            (node["required"] as? JsonArray)?.forEach { item ->
                (item as? JsonPrimitive)?.contentOrNull?.let(::add)
            }
            (node["allOf"] as? JsonArray)?.forEach { branch ->
                (branch as? JsonObject)?.let(::collect)
            }
        }
        collect(schema)
    }

    private fun codeBlockScreen(surfaceId: String): AgentScreen = AgentScreen(
        messages = listOf(
            """{"version":"v0.9","createSurface":{"surfaceId":"$surfaceId","catalogId":"${A2uiBasicCatalogV1.CatalogId}"}}""",
            """
            {
              "version": "v0.9",
              "updateComponents": {
                "surfaceId": "$surfaceId",
                "components": [
                  {"id": "root", "component": "Column", "children": ["full_code", "file_code", "minimal_code"]},
                  {
                    "id": "full_code",
                    "component": "CodeBlock",
                    "title": "Greeting.kt",
                    "language": "kotlin",
                    "code": "fun greet() = \"hi\""
                  },
                  {
                    "id": "file_code",
                    "component": "CodeBlock",
                    "filename": "script.sh",
                    "code": "echo file"
                  },
                  {
                    "id": "minimal_code",
                    "component": "CodeBlock",
                    "code": "echo ready"
                  }
                ]
              }
            }
            """.trimIndent(),
        ),
        surfaceIds = setOf(surfaceId),
        wait = true,
    )

    private fun diffCardScreen(surfaceId: String): AgentScreen = AgentScreen(
        messages = listOf(
            """{"version":"v0.9","createSurface":{"surfaceId":"$surfaceId","catalogId":"${A2uiBasicCatalogV1.CatalogId}"}}""",
            """
            {
              "version": "v0.9",
              "updateComponents": {
                "surfaceId": "$surfaceId",
                "components": [
                  {"id": "root", "component": "Column", "children": ["full_diff", "minimal_diff"]},
                  {
                    "id": "full_diff",
                    "component": "DiffCard",
                    "filePath": "src/Sample.kt",
                    "summary": "Rename helper",
                    "diff": "@@ -1,2 +1,3 @@\n-val oldValue = 1\n+val newValue = 2\n+val extra = 3"
                  },
                  {
                    "id": "minimal_diff",
                    "component": "DiffCard",
                    "diff": "+val compact = true"
                  }
                ]
              }
            }
            """.trimIndent(),
        ),
        surfaceIds = setOf(surfaceId),
        wait = true,
    )

    private fun quickApprovalScreen(
        surfaceId: String,
        approveLabel: String? = null,
        denyLabel: String? = null,
    ): AgentScreen {
        val extraLabels = buildString {
            if (approveLabel != null) append(""""approveLabel": "$approveLabel",""")
            if (denyLabel != null) append(""""denyLabel": "$denyLabel",""")
        }
        return AgentScreen(
            messages = listOf(
                """{"version":"v0.9","createSurface":{"surfaceId":"$surfaceId","catalogId":"${A2uiBasicCatalogV1.CatalogId}"}}""",
                """
                {
                  "version": "v0.9",
                  "updateComponents": {
                    "surfaceId": "$surfaceId",
                    "components": [
                      {"id": "root", "component": "Column", "children": ["approval_card"]},
                      {
                        "id": "approval_card",
                        "component": "QuickApproval",
                        "title": "Apply formatting update?",
                        "details": "Updates 1 sample file.",
                        $extraLabels
                        "approveAction": {"event": {"name": "approval_granted", "context": {"decision": "ok"}}},
                        "denyAction": {"event": {"name": "approval_denied", "context": {"decision": "no"}}}
                      }
                    ]
                  }
                }
                """.trimIndent(),
            ),
            surfaceIds = setOf(surfaceId),
            wait = true,
        )
    }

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
        const val WAIT_MS = 5_000L
    }
}
