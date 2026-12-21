package dev.hermeskotlin.ui.assistant

import dev.hermeskotlin.core.chat.ApprovalChoice
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcTransport
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When the panel keeps the screen on over the lock screen. */
class AssistantScreenHoldTest {

    private val connected = ConnectionState.Connected(
        JsonRpcClient(SilentTransport()),
        JsonObject(emptyMap()),
        GatewayUrl.parse("http://100.64.0.1:9119"),
    )
    private val lost = ConnectionState.Reconnecting(attempt = 1, retryAtMillis = 0, reason = "test")
    private val approval = InputRequest.Approval(
        id = "srq-1",
        command = "rm -rf build",
        description = "delete the build folder",
        toolName = "terminal",
        choices = listOf(ApprovalChoice.Once, ApprovalChoice.Deny),
    )

    @Test
    fun listeningHoldsTheScreen() {
        assertTrue(holdsScreen(listening = true, sending = false, ChatState(), lost))
    }

    @Test
    fun aRunningTurnHoldsTheScreen() {
        assertTrue(holdsScreen(listening = false, sending = false, ChatState(running = true), connected))
    }

    @Test
    fun aTurnWaitingOnThePersonLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(listening = false, sending = false, ChatState(running = true, inputRequests = listOf(approval)), connected))
    }

    /** Dictation is over and the turn hasn't started: the question waits on its picture or on the gateway. */
    @Test
    fun aQuestionOnItsWayHoldsTheScreen() {
        assertTrue(holdsScreen(listening = false, sending = true, ChatState(), connected))
    }

    @Test
    fun aQuestionOnItsWayOverALostConnectionLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(listening = false, sending = true, ChatState(), lost))
    }

    @Test
    fun aLostConnectionLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(listening = false, sending = false, ChatState(running = true), lost))
    }

    @Test
    fun anIdlePanelLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(listening = false, sending = false, ChatState(), connected))
    }

    private class SilentTransport : RpcTransport {
        override val incoming: Flow<String> = flow { awaitCancellation() }
        override suspend fun send(text: String) = Unit
        override suspend fun close(code: Short, reason: String) = Unit
    }
}
