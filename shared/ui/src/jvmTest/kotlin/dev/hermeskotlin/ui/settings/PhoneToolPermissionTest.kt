package dev.hermeskotlin.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.phone.PhoneTool
import dev.hermeskotlin.core.phone.PhoneToolsStatus
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class PhoneToolPermissionTest {
    private val approvalTitles = mapOf(
        PhoneTool.Sound to "Require approval to change sound controls",
        PhoneTool.Alarms to "Require approval to set alarms and timers",
        PhoneTool.Open to "Require approval to open links, maps and apps",
        PhoneTool.Clipboard to "Require approval to copy text",
        PhoneTool.Geofences to "Require approval to change watched places",
        PhoneTool.Calendar to "Require approval to change calendar events",
    )
    @Test fun permissionsAreSeparateFromToolEnablement() = runDesktopComposeUiTest(width = 360, height = 800) {
        setContent { page(AppSettings(phoneTools = true)) }
        approvalTitles.values.forEach {
            onNodeWithText(it).performScrollTo().assertIsNotEnabled()
        }
    }

    @Test fun onlyExistingWriteToolsHaveExactlyOneCompanion() = runDesktopComposeUiTest(width = 360, height = 800) {
        setContent { page(AppSettings(phoneTools = true, phoneToolsOn = PhoneTool.entries.map { it.id })) }
        approvalTitles.forEach { (tool, title) ->
            onNodeWithText(tool.title).assertExists()
            onAllNodesWithText(title).assertCountEquals(1)
            onNodeWithText(title).performScrollTo().assertIsEnabled()
        }
        onAllNodes(hasText("Require approval", substring = true)).assertCountEquals(6)
    }

    @Test fun turningOffAParentDisablesButRetainsItsPermissionPreference() = runDesktopComposeUiTest(width = 360, height = 640) {
        var settings by mutableStateOf(AppSettings(phoneTools = true, phoneToolsOn = listOf(PhoneTool.Alarms.id)))
        var changes = 0
        setContent {
            page(settings, onTool = { tool, on ->
                settings = settings.copy(phoneToolsOn = if (on) settings.phoneToolsOn + tool.id else settings.phoneToolsOn - tool.id)
            }, onPermission = { tool, on ->
                changes++
                settings = settings.copy(phoneToolsAsk = settings.phoneToolsAsk + (tool.id to on))
            })
        }
        val permission = onNodeWithText("Require approval to set alarms and timers")
        permission.performScrollTo().assertIsOn().performClick()
        onNodeWithText("Turn off").performClick()
        permission.performScrollTo().assertIsOff()
        onNodeWithText(PhoneTool.Alarms.title).performScrollTo().performClick()
        permission.performScrollTo().assertIsNotEnabled().assertIsOff().performMouseInput { click() }
        assertEquals(1, changes)
        onNodeWithText(PhoneTool.Alarms.title).performScrollTo().performClick()
        permission.performScrollTo().assertIsEnabled().assertIsOff()
    }

    @Test fun turningApprovalOffAsksFirstAndTurningItOnDoesNot() = runDesktopComposeUiTest(width = 360, height = 640) {
        var settings by mutableStateOf(AppSettings(phoneTools = true, phoneToolsOn = listOf(PhoneTool.Calendar.id)))
        val changes = mutableListOf<Pair<PhoneTool, Boolean>>()
        setContent {
            page(settings, onPermission = { tool, on ->
                changes += tool to on
                settings = settings.copy(phoneToolsAsk = settings.phoneToolsAsk + (tool.id to on))
            })
        }
        val permission = onNodeWithText("Require approval to change calendar events")
        val title = "Turn off approval for Calendar?"

        // Cancel keeps approval on and changes nothing.
        permission.performScrollTo().performClick()
        onNodeWithText(title).assertIsDisplayed()
        // Calendar writes need no app in front: the user is told they happen even while Kyllene is closed.
        onNodeWithText("even while Kyllene is closed", substring = true).assertIsDisplayed()
        onNodeWithText("Cancel").performClick()
        waitUntil { onAllNodesWithText(title).fetchSemanticsNodes().isEmpty() }
        assertEquals(emptyList(), changes)
        permission.performScrollTo().assertIsOn()

        // Turn off is the only way it goes off.
        permission.performClick()
        onNodeWithText("Turn off").performClick()
        assertEquals(listOf(PhoneTool.Calendar to false), changes)
        permission.performScrollTo().assertIsOff()

        // Back on at once, with no question.
        permission.performClick()
        assertEquals(listOf(PhoneTool.Calendar to false, PhoneTool.Calendar to true), changes)
        onAllNodesWithText(title).assertCountEquals(0)
        permission.performScrollTo().assertIsOn()
    }

    @Test fun permissionsCanBeConfiguredInLightThemeAt360dp() = runDesktopComposeUiTest(width = 360, height = 640) {
        setContent { page(AppSettings(phoneTools = true, phoneToolsOn = listOf(PhoneTool.Open.id)), scheme = ColorScheme.Light) }
        onNodeWithText("Require approval to open links, maps and apps").performScrollTo().assertIsDisplayed().assertIsOn()
        onNodeWithText("Require approval to call me").assertDoesNotExist()
    }

    @Test fun masterOffDoesNotOfferAnyToolOrPermissionSwitch() = runDesktopComposeUiTest(width = 360, height = 640) {
        setContent { page(AppSettings()) }
        onAllNodes(hasText("Require approval", substring = true)).assertCountEquals(0)
    }

    @Test fun storedReadApprovalOverridesDoNotAddCompanionControls() = runDesktopComposeUiTest(width = 360, height = 640) {
        setContent {
            page(AppSettings(
                phoneTools = true,
                phoneToolsOn = PhoneTool.entries.map { it.id },
                phoneToolsAsk = PhoneTool.entries.associate { it.id to true },
            ))
        }
        onAllNodes(hasText("Require approval", substring = true)).assertCountEquals(6)
        onNodeWithText("Require approval to read battery").assertDoesNotExist()
        onNodeWithText("Require approval to read location").assertDoesNotExist()
        onNodeWithText("Require approval to call me").assertDoesNotExist()
    }

    @androidx.compose.runtime.Composable
    private fun page(
        settings: AppSettings,
        scheme: ColorScheme = ColorScheme.Dark,
        onTool: (PhoneTool, Boolean) -> Unit = { _, _ -> },
        onPermission: (PhoneTool, Boolean) -> Unit = { _, _ -> },
    ) {
        HermesTheme(scheme) {
            CompositionLocalProvider(LocalDesktopLayout provides false) {
                PhoneToolsView(
                    settings = settings, status = PhoneToolsStatus(PhoneToolsStatus.State.On), recent = emptyList(),
                    onBack = {}, onAll = {}, onTool = onTool, onSetUp = {}, onPermission = onPermission,
                )
            }
        }
    }
}
