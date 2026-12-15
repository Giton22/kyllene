package dev.hermeskotlin.core.wear

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.BotReplyThreads
import dev.hermeskotlin.core.chat.BotReplyThreadsApi
import dev.hermeskotlin.core.chat.ShownAttachment
import dev.hermeskotlin.core.chat.TranscriptRows
import dev.hermeskotlin.core.chat.historyToMessages
import dev.hermeskotlin.core.chat.isHiddenReactionPrompt
import dev.hermeskotlin.core.chat.replyThreadRoot
import dev.hermeskotlin.core.chat.replyThreadRowId
import dev.hermeskotlin.core.chat.parseDelegationReport
import dev.hermeskotlin.core.chat.skillInvocationText
import dev.hermeskotlin.core.chat.splitAttachmentRefs
import dev.hermeskotlin.core.chat.unwrapCorrection
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.wearlink.HistoryFailure
import dev.hermeskotlin.wearlink.HistoryMessage
import dev.hermeskotlin.wearlink.HistoryPage
import dev.hermeskotlin.wearlink.HistoryRequest
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.clipForWatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Reads stored history without opening a runtime session or creating a bot conversation. */
class WatchTranscriptReader(
    private val gateways: GatewayRepository,
    private val auth: AuthApi,
    private val profiles: ProfileStore,
    private val connection: GatewayConnection,
    private val sessions: SessionsApi,
    private val bots: BotsApi,
) {
    suspend fun read(request: HistoryRequest): HistoryPage {
        fun failed(reason: HistoryFailure) = HistoryPage(request, reason)
        val saved = gateways.current() ?: return failed(HistoryFailure.SignIn)
        val gateway = saved.gatewayUrl
        if (!auth.hasStoredSession(gateway) || connection.state.value is ConnectionState.SessionExpired) return failed(HistoryFailure.SignIn)
        suspend fun current(): Boolean = gateways.current()?.gatewayUrl == gateway &&
            WatchScope(gateway.value, profiles.get(gateway)) == request.browserScope &&
            auth.hasStoredSession(gateway) && connection.state.value !is ConnectionState.SessionExpired
        if (request.scope.gateway != gateway.value || request.browserScope.gateway != gateway.value ||
            request.botProfile != null && request.scope.profile != request.botProfile || request.offset < 0 || !current()) {
            return failed(HistoryFailure.SelectionChanged)
        }
        var connecting = false
        return try {
            withTimeoutOrNull(25_000) {
                var replyThreads: BotReplyThreads? = null
                val stored = if (request.botProfile != null) {
                    connecting = true
                    connection.start(gateway)
                    val ready = connection.state.first {
                        it is ConnectionState.Connected || it is ConnectionState.SessionExpired || it is ConnectionState.Failed
                    }
                    connecting = false
                    when (ready) {
                        is ConnectionState.SessionExpired -> return@withTimeoutOrNull failed(HistoryFailure.SignIn)
                        is ConnectionState.Failed -> return@withTimeoutOrNull failed(HistoryFailure.GatewayUnavailable)
                        else -> Unit
                    }
                    if (!current()) return@withTimeoutOrNull failed(HistoryFailure.SelectionChanged)
                    val bot = bots.roster().bots.firstOrNull { it.name == request.botProfile }
                        ?: return@withTimeoutOrNull failed(HistoryFailure.BotUnavailable)
                    replyThreads = BotReplyThreadsApi.fromProfile(bot)
                    bot.canonicalSession?.openId ?: return@withTimeoutOrNull failed(HistoryFailure.NoBotHistory)
                } else request.chatId?.takeIf { it.isNotBlank() }
                    ?: return@withTimeoutOrNull failed(HistoryFailure.ChooseChat)
                if (!current()) return@withTimeoutOrNull failed(HistoryFailure.SelectionChanged)
                val result = sessions.messages(gateway, stored, limit = 20, profile = request.scope.profile, offset = request.offset)
                if (!current()) return@withTimeoutOrNull failed(HistoryFailure.SelectionChanged)
                val page = when (result) {
                    is ApiResult.Success -> result.value
                    ApiResult.SessionExpired -> return@withTimeoutOrNull failed(HistoryFailure.SignIn)
                    is ApiResult.Unavailable -> return@withTimeoutOrNull failed(HistoryFailure.GatewayUnavailable)
                    ApiResult.RateLimited -> return@withTimeoutOrNull failed(HistoryFailure.RateLimited)
                    else -> return@withTimeoutOrNull failed(HistoryFailure.ReadFailed)
                }
                replyThreads = replyThreads?.withHistory(page.messages)
                val prompts = mutableSetOf<String>()
                val legacyPrompts = mutableSetOf<String>()
                val promptsByUid = mutableMapOf<String, MutableSet<String>>()
                val legacyIds = mutableMapOf<String, Int>()
                // The phone already associates stored steers and their preceding steps with the prompt.
                val steered = if (replyThreads != null && page.messages.any { it.displayKind == "steer" }) {
                    historyToMessages(page.messages).associate { it.replyThreadRowId() to it.replyThreadRoot(replyThreads) }
                } else emptyMap()
                val rows = page.messages.mapIndexedNotNull { index, row ->
                    if (row.isHidden || row.isHiddenReactionPrompt() || row.displayKind == "failed_turn" ||
                        (row.role != "user" && row.role != "assistant")) {
                        return@mapIndexedNotNull null
                    }
                    if (TranscriptRows.compaction(row.text) != null) return@mapIndexedNotNull null
                    val text = when (row.role) {
                        "user" -> {
                            val prompt = TranscriptRows.promptText(row)
                            val restated = TranscriptRows.restatedRequest(prompt.trim())
                            val shown = restated ?: prompt
                            if (TranscriptRows.isNoise(shown.trim(), row.displayKind, row.displayMetadata) ||
                                TranscriptRows.classify(shown, row.displayKind, displayMetadata = row.displayMetadata) != null ||
                                parseDelegationReport(shown.trim()) != null) return@mapIndexedNotNull null
                            // Compaction restates the running prompt in the new session; hide it when the chat does
                            // (historyToMessages): its original is on this page, by request id or, for legacy rows, by text.
                            if (restated != null) {
                                val uids = row.requestUids
                                if (uids.any { restated in promptsByUid[it].orEmpty() }) return@mapIndexedNotNull null
                                if (row.imageCount == 0 && restated in prompts) {
                                    if (uids.isEmpty() || restated in legacyPrompts) return@mapIndexedNotNull null
                                    if (uids.singleOrNull() == row.messageUid && row.displayContent != null &&
                                        TranscriptRows.carriesRestatedRequest(row.storedText)) return@mapIndexedNotNull null
                                }
                            }
                            // What the chat shows for the prompt: the skill invocation, or the words without the files'
                            // contents, and a mark for each picture.
                            val raw = unwrapCorrection(shown)
                            val (files, words) = skillInvocationText(raw)?.let { emptyList<ShownAttachment>() to it }
                                ?: splitAttachmentRefs(raw, "watch")
                            val text = (listOf(words.trim()) + List(row.imageCount) { "[Image]" } + files.map { "[${it.name}]" })
                                .filter { it.isNotEmpty() }.joinToString("\n")
                            if (text.isNotBlank()) {
                                val said = shown.trim()
                                row.requestUids.forEach { promptsByUid.getOrPut(it) { mutableSetOf() } += said }
                                if (row.imageCount == 0) {
                                    prompts += said
                                    if (row.requestUids.isEmpty()) legacyPrompts += said
                                }
                            }
                            text
                        }
                        "assistant" -> row.text.takeUnless(TranscriptRows::isSilence) ?: return@mapIndexedNotNull null
                        else -> return@mapIndexedNotNull null
                    }
                    if (text.isBlank()) return@mapIndexedNotNull null
                    // A timestamped legacy row can recur at a shifted offset after a new turn arrives.
                    val legacy = (row.timestamp?.let { "legacy:$it:${row.role}:${row.text.hashCode()}" }
                        ?: "legacy:${request.offset + index}").let { id ->
                            // Two alike rows in one second still need their own keys on the watch's list.
                            val seen = legacyIds[id] ?: 0
                            legacyIds[id] = seen + 1
                            if (seen == 0) id else "$id:$seen"
                        }
                    val threadRow = row.id?.takeIf { replyThreads != null }
                    HistoryMessage(
                        "${row.sessionId ?: page.sessionId}:${row.id?.toString() ?: legacy}", row.role, clipForWatch(text),
                        replyThreadRow = threadRow?.let { replyThreads?.threadId(it) },
                        replyThreadRoot = threadRow?.let { replyThreads?.rootOf(it) ?: steered[it] },
                        replyThreadCount = threadRow?.let { replyThreads?.membersOf(it)?.size } ?: 0,
                    )
                }
                // Gateway offsets count every raw row, including the hidden/tool rows omitted above.
                HistoryPage(request, page.sessionId, rows,
                    (request.offset + page.messages.size).takeIf { page.messages.size >= 20 })
            } ?: if (connecting && current()) {
                connection.retry()
                failed(HistoryFailure.GatewayUnavailable)
            } else failed(HistoryFailure.GatewayTimeout)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed(HistoryFailure.ReadFailed)
        }
    }
}
