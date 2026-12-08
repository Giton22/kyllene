package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.compose.ui.testing.A2uiComponentPayload
import androidx.a2ui.compose.ui.testing.A2uiComponentStub
import androidx.a2ui.compose.ui.testing.A2uiTestController
import androidx.a2ui.compose.ui.testing.A2uiTestSurface
import androidx.a2ui.compose.ui.testing.getData
import androidx.a2ui.model.processor.A2uiSurfaceModel
import androidx.a2ui.model.protocol.A2uiComponentPayload
import androidx.a2ui.model.protocol.A2uiException
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import kotlinx.coroutines.test.runTest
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
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Isolated catalog tests for [ScreenCard], [ScreenButton], [ScreenTextField], [ScreenRow], and [ScreenList]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-xxhdpi")
class AgentScreenCatalogComponentsTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun screenCardRendersNestedCardsAccessibilityAndErrorFallback() = runTest {
        val controller = A2uiTestController(
            catalog = testCatalog(),
            initialComponents = listOf(
                node("root", "Card", "child" to "inner_card", "accessibility" to mapOf("label" to "Outer", "description" to "Summary")),
                node("inner_card", "Card", "child" to "card_body"),
                A2uiComponentPayload(id = "card_body"),
            ),
            componentStubs = listOf(A2uiComponentStub.withId("card_body") { _, mod -> Text("Stubbed body", mod) }),
        )
        setThemedSurface(controller.start())
        val outerBounds = composeRule.onNode(hasContentDescription("Outer - Summary")).assertIsDisplayed().getUnclippedBoundsInRoot()
        val bodyBounds = composeRule.onNode(hasText("Stubbed body")).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            bodyBounds.left >= outerBounds.left + 30.dp && bodyBounds.top >= outerBounds.top + 30.dp,
            "nested ScreenCard should apply both outer and inner 16dp insets: outer=$outerBounds body=$bodyBounds",
        )

        controller.failComponent("card_body", A2uiException.A2uiRuntimeException("broken child"))
        controller.waitForIdle()
        composeRule.waitForIdle()
        composeRule.onNode(hasText(PART_FAILED)).assertIsDisplayed()
    }

    @Test
    fun screenButtonDispatchesDynamicActionContextAcrossVariants() = runTest {
        var outerPrimary: Color? = null
        var expectedQuietColors: Pair<Color, Color>? = null
        var primaryBtnColors: Pair<Color, Color>? = null
        var secondaryBtnColors: Pair<Color, Color>? = null
        val controller = A2uiTestController(
            catalog = testCatalog(),
            initialComponents = listOf(
                node("root", "Column", "children" to listOf("primary_btn", "secondary_btn")),
                node(
                    "primary_btn", "Button", "child" to "primary_lbl", "variant" to "primary",
                    "action" to mapOf("event" to mapOf("name" to "confirm", "context" to mapOf("slot" to mapOf("path" to "/slot")))),
                ),
                A2uiComponentPayload(id = "primary_lbl"),
                // Omitted variant maps to Button.Variant.Secondary, styled with Kyllene's quiet fill.
                node(
                    "secondary_btn", "Button", "child" to "secondary_lbl",
                    "action" to mapOf("event" to mapOf("name" to "skip", "context" to emptyMap<String, Any>())),
                ),
                A2uiComponentPayload(id = "secondary_lbl"),
            ),
            componentStubs = listOf(
                A2uiComponentStub.withId("primary_lbl") { _, mod ->
                    primaryBtnColors = MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
                    Text("Confirm", mod)
                },
                A2uiComponentStub.withId("secondary_lbl") { _, mod ->
                    secondaryBtnColors = MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
                    Text("Skip", mod)
                },
            ),
            initialData = mapOf("slot" to "19:30"),
        )
        setThemedSurface(controller.start()) {
            outerPrimary = MaterialTheme.colorScheme.primary
            expectedQuietColors = Theme[colors][surface3] to Theme[colors][text]
        }
        assertEquals(outerPrimary, primaryBtnColors?.first, "primary button should keep outer accent color")
        assertEquals(expectedQuietColors, secondaryBtnColors, "secondary button should use Kyllene quiet fill")
        assertNotEquals(outerPrimary, expectedQuietColors?.first)

        composeRule.onNode(hasText("Confirm") and hasClickAction()).performClick()
        controller.waitForIdle()

        controller.updateData("/slot", "20:00")
        controller.waitForIdle()
        composeRule.onNode(hasText("Confirm") and hasClickAction()).performClick()
        controller.waitForIdle()

        composeRule.onNode(hasText("Skip") and hasClickAction()).performClick()
        controller.waitForIdle()

        assertEquals(3, controller.dispatchedActions.size)
        assertEquals(listOf("confirm", "confirm", "skip"), controller.outboundEvents.map { it.type })
        assertEquals("19:30", controller.outboundEvents[0].context["slot"])
        assertEquals("20:00", controller.outboundEvents[1].context["slot"])
        assertEquals("secondary_btn", controller.outboundEvents[2].componentId)
    }

    @Test
    fun screenTextFieldDefersValidationUntilEditedAndUpdatesDataModel() = runTest {
        val controller = A2uiTestController(
            catalog = testCatalog(),
            initialComponents = listOf(
                node(
                    "root", "TextField", "label" to "Name", "value" to mapOf("path" to "/name"), "variant" to "shortText",
                    "checks" to listOf(
                        mapOf(
                            "condition" to mapOf("call" to "required", "args" to mapOf("value" to mapOf("path" to "/name"))),
                            "message" to "Name is required",
                        ),
                    ),
                ),
            ),
            initialData = mapOf("name" to ""),
        )
        val surface = controller.start()
        setThemedSurface(surface)
        composeRule.onNode(hasText("Name is required")).assertDoesNotExist()

        composeRule.onNode(hasSetTextAction()).performTextInput("Ada")
        controller.waitForIdle()
        assertEquals("Ada", controller.getData<String>("/name"))

        composeRule.onNode(hasSetTextAction()).performTextClearance()
        controller.waitForIdle()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Name is required")).assertIsDisplayed()
    }

    @Test
    fun screenTextFieldDisablesEditingWhenLocalAllowsInputIsFalse() = runTest {
        val controller = A2uiTestController(
            catalog = testCatalog(),
            initialComponents = listOf(node("root", "TextField", "label" to "Read only", "value" to mapOf("path" to "/note"))),
            initialData = mapOf("note" to "Saved"),
        )
        setThemedSurface(controller.start(), allowsInput = false)
        composeRule.onNode(hasText("Saved")).assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, false))
        composeRule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test
    fun screenRowSharesWidthWithFixedButtonAndHonorsChildWeights() = runTest {
        val longText = "A very long description that wraps instead of pushing the action button off screen"
        val controller = A2uiTestController(
            catalog = testCatalog(),
            initialComponents = listOf(
                node("root", "Column", "children" to listOf("mixed_row", "weighted_row")),
                node("mixed_row", "Row", "justify" to "spaceBetween", "children" to listOf("long_text", "fixed_btn")),
                node("long_text", "Text", "text" to longText),
                node("fixed_btn", "Button", "child" to "fixed_lbl", "action" to mapOf("event" to mapOf("name" to "go", "context" to emptyMap<String, Any>()))),
                node("fixed_lbl", "Text", "text" to "Go"),
                node("weighted_row", "Row", "children" to listOf("wide_stub", "narrow_stub")),
                A2uiComponentPayload(id = "wide_stub", properties = mapOf("weight" to 2)),
                A2uiComponentPayload(id = "narrow_stub", properties = mapOf("weight" to 1)),
            ),
            componentStubs = listOf(
                A2uiComponentStub.withId("wide_stub") { _, mod -> Box(mod.height(20.dp).testTag("wide_stub")) },
                A2uiComponentStub.withId("narrow_stub") { _, mod -> Box(mod.height(20.dp).testTag("narrow_stub")) },
            ),
        )
        setThemedSurface(controller.start())
        val textBounds = composeRule.onNode(hasText(longText)).assertIsDisplayed().getUnclippedBoundsInRoot()
        val goBounds = composeRule.onNode(hasText("Go") and hasClickAction()).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(textBounds.right <= goBounds.left, "wrapping text ($textBounds) should not overlap fixed button ($goBounds)")
        assertTrue(goBounds.right - goBounds.left >= 40.dp && goBounds.right <= 360.dp, "button bounds out of range: $goBounds")

        val wide = composeRule.onNodeWithTag("wide_stub").getUnclippedBoundsInRoot()
        val narrow = composeRule.onNodeWithTag("narrow_stub").getUnclippedBoundsInRoot()
        val wideWidth = wide.right - wide.left
        val narrowWidth = narrow.right - narrow.left
        assertTrue(narrowWidth > 0.dp, "weight=1 child should have positive width: $narrow")
        assertTrue(wideWidth > narrowWidth * 1.5f, "weight=2 ($wide) should take ~2x weight=1 ($narrow)")
    }

    @Test
    fun screenListSupportsVerticalAndHorizontalDirectionsAndChildErrors() = runTest {
        val controller = A2uiTestController(
            catalog = testCatalog(),
            initialComponents = listOf(
                node("root", "Column", "children" to listOf("v_list", "h_list")),
                node("v_list", "List", "direction" to "vertical", "children" to listOf("v1", "v2")),
                node("v1", "Text", "text" to "First row"),
                node("v2", "Text", "text" to "Second row"),
                node("h_list", "List", "direction" to "horizontal", "children" to listOf("h1", "h2")),
                node("h1", "Image", "url" to "https://example.invalid/a.png"),
                node("h2", "Image", "url" to "https://example.invalid/b.png"),
            ),
            componentStubs = listOf(
                A2uiComponentStub.withType("Image") { props, mod ->
                    Box(mod.width(80.dp).height(40.dp).testTag(props[A2uiProperty.string("url")].orEmpty()))
                },
            ),
        )
        // Wrap in verticalScroll just like AgentScreenSurface: proves ScreenList avoids Material's nested LazyColumn crash.
        setThemedSurface(controller.start(), scrollable = true)
        val first = composeRule.onNode(hasText("First row")).assertIsDisplayed().getUnclippedBoundsInRoot()
        val second = composeRule.onNode(hasText("Second row")).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(second.top >= first.bottom, "vertical list should stack items: $first vs $second")

        val left = composeRule.onNodeWithTag("https://example.invalid/a.png").assertIsDisplayed().getUnclippedBoundsInRoot()
        val right = composeRule.onNodeWithTag("https://example.invalid/b.png").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(right.left >= left.right, "horizontal list should place items side by side: $left vs $right")

        controller.failComponent("v2", A2uiException.A2uiRuntimeException("list item failed"))
        controller.waitForIdle()
        composeRule.waitForIdle()
        composeRule.onNode(hasText(PART_FAILED)).assertIsDisplayed()
    }

    private fun node(id: String, type: String, vararg props: Pair<String, Any>) =
        A2uiComponentPayload(id = id, type = type, properties = props.toMap())

    private fun testCatalog(): A2uiCatalog = materialA2uiBasicCatalogV1(
        image = MaterialA2uiBasicCatalogV1Defaults.image(ScreenImages),
        video = MaterialA2uiBasicCatalogV1Defaults.video(ScreenVideos),
        audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer(ScreenAudio),
        functions = A2uiBasicCatalogV1.Functions(RuntimeEnvironment.getApplication()),
        row = ScreenRow, list = ScreenList, card = ScreenCard, button = ScreenButton, textField = ScreenTextField,
    )

    private fun setThemedSurface(
        surface: A2uiSurfaceModel,
        allowsInput: Boolean = true,
        scrollable: Boolean = false,
        onTheme: @Composable () -> Unit = {},
    ) {
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                MaterialTheme {
                    onTheme()
                    CompositionLocalProvider(
                        LocalAgentScreenLoadsRemoteImages provides false,
                        LocalAgentScreenAllowsInput provides allowsInput,
                    ) {
                        val mod = if (scrollable) Modifier.fillMaxWidth().verticalScroll(rememberScrollState()) else Modifier.fillMaxWidth()
                        A2uiTestSurface(surface = surface, modifier = mod)
                    }
                }
            }
        }
        composeRule.waitForIdle()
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
        const val PART_FAILED = "Couldn\u2019t draw this part"
    }
}
