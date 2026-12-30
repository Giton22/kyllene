package dev.hermeskotlin.ui

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

/**
 * Verifies [ReportVisibleConversation] across real Activity ON_STOP -> ON_START transitions where Android's
 * WindowRecomposer pauses frames while stopped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VisibleConversationLifecycleTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun unlockingIntoSameChatReReportsVisibleConversationAfterStop() {
        val chatA = VisibleConversation.Chat(setOf("chat-a"))
        var current: VisibleConversation = VisibleConversation.None
        val reported = mutableListOf<VisibleConversation>()

        composeRule.setContent {
            ReportVisibleConversation(chatA) {
                current = it
                reported += it
            }
        }
        composeRule.waitForIdle()
        assertEquals(chatA, current)

        // Activity stops (e.g. phone locked, or PhoneCallActivity launched over HeraldActivity).
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertEquals(VisibleConversation.None, current)

        // AppVisibility also resets to None when started == 0; clear log before unlocking back into Chat A.
        current = VisibleConversation.None
        reported.clear()

        // Unlock directly back into the same Activity and same Chat A.
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        assertEquals(chatA, current)
        assertEquals(chatA, reported.lastOrNull())
    }

    @Test
    fun unlockingIntoSameRoomReReportsVisibleRoomAfterStop() {
        val roomX = VisibleConversation.Room("room-x")
        var current: VisibleConversation = VisibleConversation.None

        composeRule.setContent {
            ReportVisibleConversation(roomX) { current = it }
        }
        composeRule.waitForIdle()
        assertEquals(roomX, current)

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertEquals(VisibleConversation.None, current)

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        assertEquals(roomX, current)
    }

    @Test
    fun pendingLinkOnResumeDoesNotReportPreviousChat() {
        val chatA = VisibleConversation.Chat(setOf("chat-a"))
        var conversation by mutableStateOf<VisibleConversation>(chatA)
        var current: VisibleConversation = VisibleConversation.None
        val reportedAfterStop = mutableListOf<VisibleConversation>()
        var tracking = false

        composeRule.setContent {
            ReportVisibleConversation(conversation) {
                current = it
                if (tracking) reportedAfterStop += it
            }
        }
        composeRule.waitForIdle()
        assertEquals(chatA, current)

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertEquals(VisibleConversation.None, current)

        // Simulates tapping Chat B's notification before the first frame after ON_START: pendingLink sets conversation to None.
        tracking = true
        conversation = VisibleConversation.None
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()

        assertEquals(VisibleConversation.None, current)
        assertFalse(chatA in reportedAfterStop)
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
}
