package dev.hermeskotlin.android.notify

import android.os.Build
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class LiveUpdateNotifier(
    private val host: ChatHost,
    private val settings: SettingsStore,
    private val connection: GatewayConnection,
    private val attention: AttentionTracker,
    private val active: ActiveSessions,
    private val visibility: AppVisibility,
    private val notifications: ChatNotifications,
    private val bots: BotNotifier,
) {
    private val selection = LiveUpdateSelection { bots.botWithChat(it) != null }

    internal fun start(scope: CoroutineScope) {
        if (Build.VERSION.SDK_INT < 36) return
        notifications.clearPreviousLiveUpdate()
        scope.launch {
            var wasIdle = false
            val enabled = settings.settings.map { it?.liveUpdates == true && it.pushAnywhere }.distinctUntilChanged()
            val open = host.session.flatMapLatest { it?.state ?: flowOf(null) }
            val connectedClient = connection.state
                .map { (it as? ConnectionState.Connected)?.client }
                .distinctUntilChanged()
            combine(enabled, connectedClient) { on, client -> client?.takeIf { on } }
                .distinctUntilChanged()
                .flatMapLatest { client ->
                    selection.clear()
                    var lastActive: Update? = null
                    if (client == null) flowOf(null)
                    else combine(
                        attention.running, attention.waiting, active.live, open, bots.liveUpdateAppearanceRevision,
                    ) { runs, waits, live, chat, appearanceRevision ->
                        if (!live.belongsTo(client)) return@combine null
                        val state = selection.update(
                            chat?.storedSessionId, runs.filterValues { it }.keys, waits.keys,
                            preferOpened = visibility.visible.value,
                        ) ?: return@combine lastActive?.copy(state = null, approval = false, appearanceRevision = appearanceRevision)
                        val title = bots.botWithChat(state.chat)?.label
                            ?: chat?.takeIf { it.storedSessionId == state.chat }?.title?.takeIf { it.isNotBlank() }
                            ?: live.rows[state.chat]?.title?.takeIf { it.isNotBlank() }
                        Update(state.chat, title, state, waits[state.chat] == Waiting.Approval, appearanceRevision)
                            .also { lastActive = it }
                    }.onStart { emit(null) }
                }
                .distinctUntilChanged()
                .combine(visibility.visible) { update, visible -> update to visible }
                .collect { (update, visible) ->
                    val working = update?.state != null
                    if (wasIdle && working) notifications.resetLiveUpdateDismissal()
                    wasIdle = update != null && !working
                    val permitted = notifications.canPost
                    when {
                        update == null -> notifications.endLiveUpdate()
                        visible || !permitted -> notifications.hideLiveUpdate()
                        else -> notifications.postLiveUpdate(update.state, update.chat, update.title, update.approval, bots)
                    }
                }
        }
    }

    private data class Update(
        val chat: String,
        val title: String?,
        val state: LiveUpdateState?,
        val approval: Boolean,
        val appearanceRevision: Long,
    )
}
