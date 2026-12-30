package dev.hermeskotlin.ui.assistant

import dev.hermeskotlin.core.chat.ApprovalChoice
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ConnectionRequest
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.InstallAttempt
import dev.hermeskotlin.core.chat.InstallState
import dev.hermeskotlin.core.chat.McpInstall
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

    private val home = GatewayUrl.parse("http://100.64.0.1:9119")
    private val work = GatewayUrl.parse("https://hermes.work.example")
    private val connected = ConnectionState.Connected(
        JsonRpcClient(SilentTransport()),
        JsonObject(emptyMap()),
        home,
    )
    private val connectedOther = ConnectionState.Connected(
        JsonRpcClient(SilentTransport()),
        JsonObject(emptyMap()),
        work,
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
        assertTrue(holdsScreen(AssistantPhase.Ready, listening = true, sending = false, ChatState(), home, lost))
    }

    @Test
    fun aRunningTurnHoldsTheScreen() {
        assertTrue(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true), home, connected))
    }

    @Test
    fun aTurnWaitingOnThePersonLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true, inputRequests = listOf(approval)), home, connected))
    }

    @Test
    fun aTurnWaitingOnAConnectionRequestLetsTheScreenTimeOut() {
        val pending = ConnectionRequest(
            id = "op-1",
            seq = 1,
            deadlineMillis = 60_000,
            installs = listOf(McpInstall(name = "github", launch = "npx server", state = InstallState.Pending)),
        )
        val failed = ConnectionRequest(
            id = "op-2",
            seq = 1,
            deadlineMillis = 60_000,
            installs = listOf(McpInstall(name = "github", launch = "npx server", state = InstallState.Failed)),
        )
        val desktopOnly = ConnectionRequest(
            id = "op-3",
            seq = 1,
            deadlineMillis = 60_000,
            installs = listOf(McpInstall(name = "github", state = InstallState.Pending)),
        )
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true, connectionRequest = pending), home, connected))
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true, connectionRequest = failed), home, connected))
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true, connectionRequest = desktopOnly), home, connected))
    }

    @Test
    fun anActiveInstallOrSendingConnectionAnswerStillHoldsTheScreen() {
        val installing = ConnectionRequest(
            id = "op-2",
            seq = 1,
            deadlineMillis = 60_000,
            installs = listOf(McpInstall(name = "github", launch = "npx server", state = InstallState.Installing)),
        )
        val answering = ConnectionRequest(
            id = "op-3",
            seq = 1,
            deadlineMillis = 60_000,
            installs = listOf(McpInstall(name = "github", launch = "npx server", state = InstallState.Pending)),
            sending = InstallAttempt("github"),
        )
        val settled = ConnectionRequest(
            id = "op-4",
            seq = 2,
            deadlineMillis = 60_000,
            installs = listOf(McpInstall(name = "github", state = InstallState.Connected)),
        )
        assertTrue(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true, connectionRequest = installing), home, connected))
        assertTrue(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true, connectionRequest = answering), home, connected))
        assertTrue(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true, connectionRequest = settled), home, connected))
    }

    /** Dictation is over and the turn hasn't started: the question waits on its picture or on the gateway. */
    @Test
    fun aQuestionOnItsWayHoldsTheScreen() {
        assertTrue(holdsScreen(AssistantPhase.Ready, listening = false, sending = true, ChatState(), home, connected))
    }

    @Test
    fun aQuestionOnItsWayOverALostConnectionLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = true, ChatState(), home, lost))
    }

    @Test
    fun aLostConnectionLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true), home, lost))
    }

    @Test
    fun aConnectionToAnotherGatewayLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true), home, connectedOther))
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = true, ChatState(), home, connectedOther))
    }

    @Test
    fun aStaleSessionWhileLoadingOrSignedOutLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(AssistantPhase.Loading, listening = false, sending = false, ChatState(running = true), home, connected))
        assertFalse(holdsScreen(AssistantPhase.SignedOut, listening = false, sending = false, ChatState(running = true), home, connected))
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(running = true), sessionGateway = null, connected))
    }

    @Test
    fun anIdlePanelLetsTheScreenTimeOut() {
        assertFalse(holdsScreen(AssistantPhase.Ready, listening = false, sending = false, ChatState(), home, connected))
    }

    private class SilentTransport : RpcTransport {
        override val incoming: Flow<String> = flow { awaitCancellation() }
        override suspend fun send(text: String) = Unit
        override suspend fun close(code: Short, reason: String) = Unit
    }
}
