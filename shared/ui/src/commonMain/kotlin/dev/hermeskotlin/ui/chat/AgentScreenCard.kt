package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldAlert
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.AgentScreen
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.replyThreadRoot
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ScreenView
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.TranscriptEvent
import dev.hermeskotlin.core.chat.screenViews
import dev.hermeskotlin.core.phone.AgentScreens
import dev.hermeskotlin.core.phone.AgentScreens.DesktopStage
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.getKoin

/**
 * What the app lends the agent's screens: the screens a `phone_show_ui` call waits on now, and where it's said
 * that one is on screen ([onShown]), a tap ([onAnswer]), a screen that failed or ended ([onFail]) and what a card
 * draws, for a later call that updates it ([onDrawn]) go. Each takes the chat's stored id first.
 */
internal class AgentScreenContext(
    val live: List<AgentScreens.Live>,
    val onShown: (chat: String?, surfaceIds: Set<String>, transcriptId: String) -> Unit,
    /** True when a call waiting on the screen took the tap. */
    val onAnswer: (chat: String?, surfaceId: String, result: JsonElement, transcriptId: String) -> Boolean,
    val onFail: (chat: String?, surfaceId: String, message: String, transcriptId: String) -> Unit,
    val onDrawn: (chat: String?, screen: AgentScreen) -> Unit = { _, _ -> },
    val took: (chat: String?, screen: AgentScreen) -> Boolean = { _, _ -> true },
    val registry: AgentScreens? = null,
    val gatewayCards: List<AgentScreens.GatewayCard> = emptyList(),
    private val desktopCalls: List<AgentScreens.DesktopCall> = emptyList(),
) {
    fun desktopCall(chat: String?, id: String) = desktopCalls.find { it.chat == chat && it.id == id }

    companion object {
        val None = AgentScreenContext(emptyList(), { _, _, _ -> }, { _, _, _, _ -> false }, { _, _, _, _ -> })
    }
}

internal val LocalAgentScreens = compositionLocalOf { AgentScreenContext.None }

/** A standalone gateway card does not fetch images merely because the request arrived. */
internal val LocalAgentScreenLoadsRemoteImages = compositionLocalOf { true }
internal val LocalAgentScreenAllowsInput = compositionLocalOf { true }

@Composable
internal fun rememberAgentScreenContext(): AgentScreenContext {
    val koin = getKoin()
    val agentScreens = remember(koin) { koin.getOrNull<AgentScreens>() } ?: return LocalAgentScreens.current
    val liveScreens by agentScreens.live.collectAsStateWithLifecycle()
    val screensGot by agentScreens.got.collectAsStateWithLifecycle()
    val desktopCalls by agentScreens.desktop.collectAsStateWithLifecycle()
    val gatewayCards by agentScreens.gatewayCards.collectAsStateWithLifecycle()
    return remember(liveScreens, screensGot, desktopCalls, gatewayCards) {
        AgentScreenContext(
            liveScreens,
            onShown = { chat, ids, call -> agentScreens.shown(chat, ids, transcriptId = call) },
            onAnswer = { chat, id, result, call -> agentScreens.answer(chat, id, result, transcriptId = call) },
            onFail = { chat, id, message, call -> agentScreens.fail(chat, id, message, transcriptId = call) },
            // Only a chat Kyllene knows the id of: the phone's calls are kept by it.
            onDrawn = { chat, screen -> if (chat != null) agentScreens.drawn(screen, chat) },
            took = { chat, screen -> AgentScreens.took(screen, chat, screensGot) },
            registry = agentScreens,
            desktopCalls = desktopCalls,
            gatewayCards = gatewayCards,
        )
    }
}

/** The stored id of the chat the screens are drawn in, so a tap answers that chat's call only. */
internal val LocalAgentScreenChat = compositionLocalOf<String?> { null }

@Composable
internal expect fun agentScreenRendererAvailable(): Boolean

/**
 * Sends an answer when no call waits on the card. Null when the chat cannot send taps (for example a preview).
 */
internal val LocalAgentScreenSend = compositionLocalOf<((String, (SendOutcome) -> Unit) -> Unit)?> { null }

/**
 * Draws [screen], the call [key]'s. Taps go to [onAnswer] only while [takesTaps]; at other times it's a picture of
 * what the agent showed. A drawing error goes to [onFail] once [live] (a call waits on it), even if it came before.
 */
@Composable
internal expect fun AgentScreenSurface(
    key: String,
    screen: AgentScreen,
    live: Boolean,
    takesTaps: Boolean,
    onAnswer: (surfaceId: String, result: JsonElement) -> Unit,
    onFail: (surfaceId: String, message: String) -> Unit,
    modifier: Modifier = Modifier,
    onRendered: (Set<String>) -> Unit = {},
    draftKey: String = key,
    revision: String = key,
    validateOnly: Boolean = false,
)

/**
 * The chat's screens ([byCall], from [screenViews]) and which of them still take a tap that no call waits on
 * ([open], by the id of the call whose card it is): it's sent as the user's next message. Only the newest screen
 * does, until the user sends something of their own after it, or while it's from history the agent no longer holds
 * (before a compression, or from a session the chat moved on from). Turns the user didn't start (a scheduled job's
 * message, a subagent or `/bg` reporting back, the agent carrying on) and a reply still streaming leave it open.
 * [earlier] are the open ones with something newer below them, so the card says it was asked earlier.
 */
internal class ScreenViews(
    val byCall: Map<String, ScreenView>,
    val open: Set<String> = emptySet(),
    val earlier: Set<String> = emptySet(),
) {
    companion object {
        fun of(messages: List<ChatMessage>, took: (AgentScreen) -> Boolean = { true }) =
            of(messages, screenViews(calls(messages), took))

        fun of(messages: List<ChatMessage>, views: Map<String, ScreenView>): ScreenViews {
            // The screen the agent drew or changed last replaces the ones above it: an update asks again on an older
            // card. What counts is that newest call, not the one that made the card (made before a compression, say).
            val order = calls(messages).withIndex().associate { (i, call) -> call.id to i }
            val newest = views.values.maxByOrNull { order[it.latest.id] ?: -1 }?.takeUnless { it.latest.earlier }
                ?: return ScreenViews(views)
            val at = messages.indexOfLast { message ->
                (message as? ChatMessage.Assistant)?.tools?.any { it.id == newest.latest.id } == true
            }
            if (at < 0) return ScreenViews(views)
            val after = messages.subList(at + 1, messages.size)
            if (after.any(::movesOn)) return ScreenViews(views)
            val open = setOf(newest.owner.id)
            return ScreenViews(views, open, earlier = if (after.isEmpty()) emptySet() else open)
        }

        /** Every tool call in the chat, in order: what the screens are made from. */
        fun calls(messages: List<ChatMessage>): List<ToolActivity> =
            messages.flatMap { (it as? ChatMessage.Assistant)?.tools.orEmpty() }

        /**
         * A message after which no screen above it takes a tap: one the user sent (typed, spoken, a suggested reply,
         * a steer, a tap on another screen, on any device), or a compaction. Machinery the agent reads (a scheduled
         * job, a subagent's report, a plugin's prompt) never shows as a prompt: it's an event, a notice or nothing.
         */
        fun movesOn(message: ChatMessage): Boolean = message is ChatMessage.User ||
            when (val event = (message as? ChatMessage.Event)?.event) {
                is TranscriptEvent.Compaction -> true
                // The history folds a compaction with the system lines next to it.
                is TranscriptEvent.SystemMessages -> event.entries.any { it is TranscriptEvent.Compaction }
                else -> false
            }
    }
}

/** Recheck before sending a tap from a card whose transcript may have changed since it was drawn. */
internal data class CardAnswerBoundary(val prompt: String?, val call: ToolActivity?, val thread: Long?)

internal fun ChatState.cardAnswerBoundary(): CardAnswerBoundary {
    val prompt = messages.lastOrNull(ScreenViews::movesOn)?.key
    return messages.asReversed().firstNotNullOfOrNull { message ->
        (message as? ChatMessage.Assistant)?.tools?.lastOrNull { it.agentScreen != null }?.let {
            CardAnswerBoundary(prompt, it, message.replyThreadRoot(replyThreads))
        }
    } ?: CardAnswerBoundary(prompt, null, null)
}

internal val LocalScreenViews = compositionLocalOf { ScreenViews(emptyMap()) }

/**
 * A screen the agent drew with `phone_show_ui`, under the reply that made it, with what later calls changed on
 * it: a card, with an accent edge while it waits. The newest of those calls is the one that waits or ended.
 */
@Composable
internal fun AgentScreenCard(view: ScreenView, open: Boolean, askedEarlier: Boolean = false) {
    val screen = view.screen
    val call = view.latest
    if (!agentScreenRendererAvailable()) return
    val context = LocalAgentScreens.current
    val chat = LocalAgentScreenChat.current
    val desktopCall = context.desktopCall(chat, call.id)
    val stage = desktopCall?.stage
    val waits = screen.wait && call.running
    val live = waits && if (isDesktop) {
        desktopCall?.takesTaps == true
    } else {
        context.live.any { waiting -> screen.surfaceIds.any { waiting.matches(chat, it, call.id) } }
    }
    var wasLive by rememberSaveable(call.id) { mutableStateOf(false) }
    var tappedLive by rememberSaveable(call.id) { mutableStateOf(false) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycle.isAtLeast(Lifecycle.State.STARTED)
    // Ready and Showing use the same browser result. Validation is a separate callback.
    val validating = stage == DesktopStage.Validating
    var rendered by remember(call.id, screen.messages, validating) { mutableStateOf<Set<String>>(emptySet()) }
    var drawError by remember(call.id, screen.messages, validating) { mutableStateOf<String?>(null) }
    if (live) wasLive = true
    if (isDesktop) {
        LaunchedEffect(chat, call.id, stage, rendered, drawError, started) {
            if (stage != null && stage != DesktopStage.Ready && call.running && started) {
                val registry = context.registry ?: return@LaunchedEffect
                val error = drawError
                if (error != null) {
                    screen.surfaceIds.forEach { registry.fail(chat, it, error, call.id) }
                } else if (validating) {
                    registry.validated(chat, rendered, call.id)
                } else {
                    registry.shown(chat, rendered, call.id)
                }
            } else if (!call.running && !call.failed && rendered.containsAll(screen.surfaceIds)) {
                context.onDrawn(chat, screen)
            }
        }
    } else {
        LaunchedEffect(chat, screen.messages) { context.onDrawn(chat, screen) }
        if (waits && (live || !wasLive) && lifecycle.isAtLeast(Lifecycle.State.RESUMED)) {
            LaunchedEffect(chat, screen.surfaceIds) {
                while (true) {
                    context.onShown(chat, screen.surfaceIds, call.id)
                    delay(SHOWN_EVERY_MS)
                }
            }
        }
    }
    // The call ended unanswered here (stopped, or the agent gave up): the phone stops waiting too. Only a call
    // seen running: an old one in the history must not end a new call that reuses its surface id.
    var wasRunning by rememberSaveable(call.id) { mutableStateOf(call.running) }
    LaunchedEffect(call.running) {
        if (wasRunning && !call.running) screen.surfaceIds.forEach {
            if (isDesktop) context.registry?.fail(chat, it, ENDED, call.id)
            else context.onFail(chat, it, ENDED, call.id)
        }
        wasRunning = call.running
    }
    // When no call waits, an open card can steer the running turn or send the user's next message.
    val send = LocalAgentScreenSend.current
    // Read when the tap comes, not as composed: taps come one after another, faster than the card recomposes.
    val sent = rememberSaveable(call.id) { mutableStateOf(false) }
    // The pending user row closes a recreated card. Only a settled send belongs in saved UI state.
    val sending = remember(call.id) { mutableStateOf(false) }
    fun sendAnswer(result: JsonElement) {
        val sendAnswer = send ?: return
        sending.value = true
        sendAnswer(screenTapMessage(result)) {
            sent.value = it != SendOutcome.NotSent
            sending.value = false
        }
    }
    // A tap while the screen is drawn but its call's request hasn't reached the phone yet ("Opening…"): kept, as
    // [surface, answer], and handed to the call once it waits, or sent as the next message if it never does.
    var held by rememberSaveable(call.id) { mutableStateOf<String?>(null) }
    val heldTap = remember(held) { held?.let(::heldTap) }
    // Answered: the call returned a tap, or one was tapped here while it waited (its result may not be in yet). A
    // call that failed wasn't, even after a tap (the answer was too long, say): the user can tap again.
    val answered = !call.failed && (tappedLive || call.output.orEmpty().contains("\"event\""))
    val opening = waits && !live && !wasLive && !answered
    val replies = open && send != null && !call.running && !answered && !sent.value && !sending.value && heldTap == null
    LaunchedEffect(live, heldTap) {
        val (surface, result) = heldTap ?: return@LaunchedEffect
        if (!live) return@LaunchedEffect
        val answeredHere = if (isDesktop) context.registry?.answer(chat, surface, result, call.id) == true
        else context.onAnswer(chat, surface, result, call.id)
        if (answeredHere) {
            tappedLive = true
            held = null
        }
    }
    LaunchedEffect(call.running, heldTap, send, answered, open) {
        val (_, result) = heldTap ?: return@LaunchedEffect
        if (call.running || send == null || sent.value || sending.value) return@LaunchedEffect
        // Answered anyway (on another device, say), the chat moved on from it, or the call ended for another reason
        // than not being shown (the user stopped it, say): the kept tap has nothing to answer. An open card takes a
        // tap again.
        if (answered || !open || AgentScreens.NOT_SHOWN !in call.output.orEmpty()) {
            held = null
            return@LaunchedEffect
        }
        // The call ended without taking it (the phone never showed it in time): it goes as words.
        held = null
        sendAnswer(result)
    }
    val takesTaps = live || replies || (opening && heldTap == null)
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AgentScreenSurface(
            // The card's own call: a later update is drawn on the same screen, keeping what the user typed.
            key = view.owner.id,
            screen = screen,
            live = live,
            takesTaps = takesTaps,
            onAnswer = { surface, result ->
                if (live) {
                    // Only a tap a call took: one just after the turn stopped went nowhere, and may be tapped again.
                    val answeredHere = if (isDesktop) context.registry?.answer(chat, surface, result, call.id) == true
                    else context.onAnswer(chat, surface, result, call.id)
                    if (answeredHere) tappedLive = true
                } else if (opening && held == null) {
                    held = JsonArray(listOf(JsonPrimitive(surface), result)).toString()
                } else if (replies && !sent.value && !sending.value) {
                    sendAnswer(result)
                }
            },
            onFail = { surface, message ->
                if (isDesktop) drawError = message else context.onFail(chat, surface, message, call.id)
            },
            onRendered = { rendered = it },
            draftKey = JsonArray(listOf(JsonPrimitive(chat), JsonPrimitive(view.owner.id))).toString(),
            revision = call.id,
            validateOnly = validating,
            modifier = Modifier
                .fillMaxWidth()
                // Bounded, since the chat is a lazy list; a taller screen scrolls inside the card.
                .heightIn(max = 560.dp)
                .clip(shape)
                .background(Theme[colors][surface])
                .border(1.dp, if (takesTaps || heldTap != null) Theme[colors][accentSoft] else Theme[colors][stroke], shape)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        )
        val note = when {
            live -> stringResource(Res.string.chat_screen_waiting)
            heldTap != null -> stringResource(Res.string.chat_screen_held)
            opening -> stringResource(Res.string.chat_screen_opening)
            replies && askedEarlier ->
                stringResource(if (isDesktop) Res.string.chat_screen_asked_earlier_click else Res.string.chat_screen_asked_earlier_tap)
            replies -> stringResource(if (isDesktop) Res.string.chat_screen_click_answers else Res.string.chat_screen_tap_answers)
            else -> null
        }
        if (note != null) {
            Text(
                note,
                style = Theme[typography][caption],
                color = if (takesTaps || heldTap != null) Theme[colors][accentText] else Theme[colors][textTertiary],
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

/** A tap kept while its screen opened, as the card saves it: its surface and its answer. */
private fun heldTap(saved: String): Pair<String, JsonElement>? {
    val parts = runCatching { Json.parseToJsonElement(saved) }.getOrNull() as? JsonArray ?: return null
    val surface = (parts.getOrNull(0) as? JsonPrimitive)?.contentOrNull ?: return null
    return surface to (parts.getOrNull(1) ?: return null)
}

/** A live, request-scoped card whose provenance is displayed by Kyllene outside the remote surface. */
@Composable
internal fun GatewayAgentScreenCard(card: AgentScreens.GatewayCard) {
    val registry = LocalAgentScreens.current.registry ?: return
    if (!agentScreenRendererAvailable()) return
    val (call, screen) = card
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val minimum = if (isDesktop) Lifecycle.State.STARTED else Lifecycle.State.RESUMED
    val validating = call.stage == DesktopStage.Validating
    var rendered by remember(call.id, validating) { mutableStateOf<Set<String>>(emptySet()) }
    var visible by remember(card.cardId) { mutableStateOf(false) }
    LaunchedEffect(call.stage, rendered, state, visible) {
        if (!state.isAtLeast(minimum)) return@LaunchedEffect
        when (call.stage) {
            DesktopStage.Validating -> registry.validated(call.chat, rendered, call.id)
            DesktopStage.Showing -> if (visible) registry.shown(call.chat, rendered, call.id)
            DesktopStage.Ready -> Unit
        }
    }

    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val takesTaps = visible && call.takesTaps && state.isAtLeast(minimum)
    val active = call.takesTaps || call.stage != DesktopStage.Ready
    Column(
        modifier = Modifier.onGloballyPositioned { coordinates ->
            val bounds = coordinates.boundsInWindow()
            visible = !bounds.isEmpty
        },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.padding(start = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(
                Lucide.ShieldAlert,
                contentDescription = null,
                tint = if (active) Theme[colors][warning] else Theme[colors][textTertiary],
                modifier = Modifier.size(13.dp),
            )
            Text(
                stringResource(Res.string.chat_gateway_screen_title),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }
        CompositionLocalProvider(
            LocalAgentScreenLoadsRemoteImages provides false,
            LocalAgentScreenAllowsInput provides takesTaps,
        ) {
            AgentScreenSurface(
                key = card.cardId,
                screen = screen,
                live = true,
                takesTaps = takesTaps,
                onAnswer = { surface, result ->
                    if (visible && lifecycle.currentState.isAtLeast(minimum)) registry.answer(call.chat, surface, result, call.id)
                },
                onFail = { surface, message -> registry.fail(call.chat, surface, message, call.id) },
                onRendered = { rendered = it },
                draftKey = JsonArray(listOf(JsonPrimitive(call.chat), JsonPrimitive(card.cardId))).toString(),
                revision = call.id,
                validateOnly = validating,
                modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp).clip(shape)
                    .background(Theme[colors][surface])
                    .border(1.dp, if (takesTaps) Theme[colors][accentSoft] else Theme[colors][stroke], shape)
                    .padding(12.dp),
            )
        }
        val note = when {
            takesTaps -> stringResource(Res.string.chat_screen_waiting)
            call.stage != DesktopStage.Ready -> stringResource(Res.string.chat_screen_opening)
            else -> null
        }
        if (note != null) {
            Text(
                note,
                style = Theme[typography][caption],
                color = if (takesTaps) Theme[colors][accentText] else Theme[colors][textTertiary],
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

/**
 * A tap on a screen no call waits on, as the user's message to the agent: the action's name, and what it and
 * the screen's form carried, so the agent reads the same as a waiting call would have returned.
 */
internal fun screenTapMessage(result: JsonElement): String {
    val tap = result as? JsonObject ?: return "Tapped a button on the screen you showed."
    val event = (tap["event"] as? JsonPrimitive)?.contentOrNull ?: "a button"
    val more = buildJsonObject {
        (tap["context"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { put("context", it) }
        (tap["data"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { put("data", it) }
    }
    val said = "Tapped “$event” on the screen you showed"
    return if (more.isEmpty()) "$said." else "$said: $more"
}

private const val SHOWN_EVERY_MS = 2_000L
private const val ENDED = "The call ended before the user answered."
