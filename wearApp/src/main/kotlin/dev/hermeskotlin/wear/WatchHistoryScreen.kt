package dev.hermeskotlin.wear

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.hermeskotlin.wearlink.HistoryFailure
import dev.hermeskotlin.wearlink.HistoryMessage

// A reply can be visible inline while its root is on an older page.
internal val HistoryMessage.threadActionRow: Long? get() = replyThreadRow.takeIf { replyThreadRoot == null }

/** Gateway-backed reading with the watch's existing local voice for optional read-aloud. */
@Composable
internal fun WatchHistoryScreen(link: WatchLink, store: WatchStore, speech: SpeechOut) {
    val page by link.history.collectAsState()
    val loading by link.historyLoading.collectAsState()
    val chat by store.chat.collectAsState()
    val phone by link.phone.collectAsState()
    val state = rememberTransformingLazyColumnState()
    var refreshOnEntry by rememberSaveable { mutableStateOf(true) }
    var positioned by rememberSaveable(chat.id, chat.botProfile, chat.scope) { mutableStateOf(false) }
    val selectedChat = chat.id.takeIf { chat.botProfile == null }
    var thread by rememberSaveable(selectedChat, chat.botProfile, chat.scope) { mutableStateOf<Long?>(null) }
    var draft by rememberSaveable(thread) { mutableStateOf("") }
    var pendingAsk by rememberSaveable(selectedChat, chat.botProfile, chat.scope) { mutableStateOf<String?>(null) }
    var pendingRoot by rememberSaveable(selectedChat, chat.botProfile, chat.scope) { mutableStateOf<Long?>(null) }
    var replyError by rememberSaveable(thread) { mutableStateOf<String?>(null) }
    val threadChanged = stringResource(R.string.wear_history_transcript_changed)
    val turn by link.turn.collectAsState()
    BackHandler(enabled = thread != null) { thread = null }
    DisposableEffect(link, thread) {
        link.showReplyThread(thread)
        onDispose { link.showReplyThread(null) }
    }
    LaunchedEffect(turn?.running, turn?.askId) {
        // The saved draft and pending ID can outlive the in-memory turn after process death.
        if (pendingAsk != null && pendingAsk != link.turn.value?.askId) {
            pendingAsk = null
            pendingRoot = null
            return@LaunchedEffect
        }
        val completed = turn?.takeIf { !it.running && it.askId == pendingAsk } ?: return@LaunchedEffect
        val done = completed.update.phase == dev.hermeskotlin.wearlink.ReplyPhase.Done
        if (thread == pendingRoot) {
            replyError = completed.update.error
            if (done && draft.trim() == completed.asked) draft = ""
        }
        pendingAsk = null
        pendingRoot = null
        if (done) link.readHistory(replacePending = true)
    }
    // Short pieces stay scrollable within the narrow middle of a round display, even for a very long answer.
    val pieces = remember(page?.messages, thread) {
        val messages = page?.messages.orEmpty()
        val shown = thread?.let { root -> messages.filter { it.replyThreadRow == root || it.replyThreadRoot == root } }
            ?: messages.filter { row -> row.replyThreadRoot == null || messages.none { it.replyThreadRow == row.replyThreadRoot } }
        shown.flatMap { message ->
            val parts = historyTextParts(message.text)
            parts.mapIndexed { index, text ->
                HistoryPiece("${message.id}:$index", message.role, text,
                    message.text.takeIf { message.role == "assistant" && index == parts.lastIndex },
                    message.threadActionRow.takeIf { index == parts.lastIndex }, message.replyThreadCount)
            }
        }
    }
    LaunchedEffect(chat.id, chat.botProfile, chat.scope, phone == PhoneState.Ready) {
        if (phone == PhoneState.Ready) {
            link.loadHistory(onEntry = refreshOnEntry)
            refreshOnEntry = false
        }
    }
    LaunchedEffect(page?.request?.requestId, pieces.size, loading, refreshOnEntry) {
        if (!refreshOnEntry && !positioned && !link.historyLoading.value && pieces.isNotEmpty()) {
            state.scrollToItem(pieces.size + 1)
            positioned = true
        }
    }
    LaunchedEffect(state, positioned) {
        snapshotFlow {
            if (positioned && state.isScrollInProgress && state.lastScrolledBackward && state.anchorItemIndex <= 1 &&
                !loading && page?.error == null) page?.nextOffset else null
        }.collect { if (it != null) link.readHistory(older = true) }
    }
    // A bot answers under its own name (the title its pick saved); an ordinary chat is Hermes.
    val replier = chat.botProfile?.let { chat.title ?: it } ?: stringResource(R.string.wear_history_assistant)
    ScreenScaffold(scrollState = state) { padding ->
        TransformingLazyColumn(state = state, contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()), modifier = Modifier.fillMaxSize()) {
            item(key = "title") {
                Text(if (thread != null) stringResource(R.string.wear_reply_thread) else chat.title ?: stringResource(R.string.wear_history_title), modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp),
                    textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
            }
            item(key = "older") {
                // Centred, as the round screen narrows towards its top and bottom; what happened reads before Refresh.
                Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    if (page?.nextOffset != null) Button(onClick = { link.readHistory(older = true) }, enabled = !loading,
                        label = { Text(stringResource(R.string.wear_history_earlier)) })
                    if (loading) Text(stringResource(R.string.wear_history_loading), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                    val error = page?.failure?.let { stringResource(it.messageRes()) } ?: page?.error
                    if (error != null) Text(error, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                    if (!loading && pieces.isEmpty() && error == null) Text(if (page == null) {
                        if (phone == PhoneState.Ready) stringResource(R.string.wear_history_prompt) else stringResource(R.string.wear_phone_not_connected_detail)
                    } else if (page?.nextOffset != null) stringResource(R.string.wear_history_empty_page) else stringResource(R.string.wear_history_empty),
                        textAlign = TextAlign.Center)
                    if (!loading) Button(onClick = { positioned = false; link.readHistory() }, label = { Text(stringResource(R.string.wear_history_refresh)) })
                }
            }
            pieces.forEach { (id, role, text, readAloud, threadRow, count) ->
                item(key = id) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (role == "user") stringResource(R.string.wear_history_you) else replier, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                        Text(text, style = MaterialTheme.typography.bodyMedium)
                        if (thread == null && threadRow != null) {
                            Button(onClick = { thread = threadRow }, label = {
                                Text(if (count == 0) stringResource(R.string.wear_reply_in_thread)
                                    else stringResource(R.string.wear_view_reply_thread, count))
                            })
                        }
                        if (readAloud != null) IconButton(onClick = { speech.say("history:$id", spokenText(readAloud)) }) {
                            Icon(painterResource(R.drawable.ic_volume), stringResource(R.string.wear_history_read),
                                modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
            if (thread != null) item(key = "thread-composer") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    replyError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    val label = stringResource(R.string.wear_reply_in_thread)
                    BasicTextField(
                        draft, { draft = it },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier.fillMaxWidth(),
                        decorationBox = { field ->
                            Column {
                                if (draft.isEmpty()) Text(label)
                                field()
                            }
                        },
                    )
                    Button(onClick = {
                        val root = thread ?: return@Button
                        if (draft.isBlank() || pendingAsk != null) return@Button
                        pendingAsk = link.replyInThread(root, draft)
                        pendingRoot = root.takeIf { pendingAsk != null }
                        replyError = threadChanged.takeIf { pendingAsk == null }
                    }, enabled = draft.isNotBlank() && phone == PhoneState.Ready && turn?.running != true && pendingAsk == null,
                        label = { Text(stringResource(R.string.wear_reply_send)) })
                    Button(onClick = { thread = null }, label = { Text(stringResource(R.string.wear_thread_back)) })
                }
            }
        }
    }
}

private fun HistoryFailure.messageRes(): Int = when (this) {
    HistoryFailure.SignIn -> R.string.wear_history_sign_in
    HistoryFailure.SelectionChanged -> R.string.wear_history_selection_changed
    HistoryFailure.GatewayUnavailable -> R.string.wear_history_gateway_unavailable
    HistoryFailure.BotUnavailable -> R.string.wear_history_bot_unavailable
    HistoryFailure.NoBotHistory -> R.string.wear_history_no_bot_history
    HistoryFailure.ChooseChat -> R.string.wear_history_choose_chat
    HistoryFailure.ReadFailed -> R.string.wear_history_read_failed
    HistoryFailure.GatewayTimeout -> R.string.wear_history_gateway_timeout
    HistoryFailure.RateLimited -> R.string.wear_history_rate_limited
    HistoryFailure.PageTooLarge -> R.string.wear_history_page_too_large
    HistoryFailure.TranscriptChanged -> R.string.wear_history_transcript_changed
}

private data class HistoryPiece(
    val id: String, val role: String, val text: String, val readAloud: String?, val threadRow: Long?, val replyThreadCount: Int,
)

internal fun historyTextParts(text: String): List<String> = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 600, text.length)
        // Each part is rendered alone: keep both halves of an emoji or other supplementary character together.
        if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        add(text.substring(start, end))
        start = end
    }
}
