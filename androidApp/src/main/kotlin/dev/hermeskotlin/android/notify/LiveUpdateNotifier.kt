package dev.hermeskotlin.android.notify

import android.os.Build
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.Waiting
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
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
    private val settings: SettingsStore,
    private val connection: GatewayConnection,
    private val attention: AttentionTracker,
    private val visibility: AppVisibility,
    private val notifications: ChatNotifications,
    private val bots: BotNotifier,
) {
    private val selection = LiveUpdateSelection { bots.botWithChat(it) != null }
    private val lifecycle = LiveUpdateLifecycle()

    internal fun start(scope: CoroutineScope) {
        if (Build.VERSION.SDK_INT < 36) return
        notifications.clearPreviousLiveUpdate()
        scope.launch {
            val enabled = settings.settings.map { it?.liveUpdates == true && it.pushAnywhere }.distinctUntilChanged()
            val link = connection.state
                .map { (it as? ConnectionState.Connected)?.let { connected -> connected.client to connected.gateway.value } }
                .distinctUntilChanged()
            combine(enabled, link) { on, link -> link?.takeIf { on } }
                .distinctUntilChanged()
                .flatMapLatest { link ->
                    selection.clear()
                    var lastActive: Update? = null
                    if (link == null) flowOf(null)
                    else combine(attention.liveAttention, bots.liveUpdateAppearanceRevision) { snapshot, appearanceRevision ->
                        val (client, gateway) = link
                        val (live, chat, runs, waits, openProfile) = snapshot
                        if (!live.belongsTo(client)) return@combine null
                        val state = selection.update(
                            chat?.storedSessionId, runs.filterValues { it }.keys, waits.keys,
                            preferOpened = visibility.visible.value,
                        ) ?: return@combine lastActive?.copy(state = null, approval = false, appearanceRevision = appearanceRevision)
                        val title = bots.botWithChat(state.chat)?.label
                            ?: chat?.takeIf { it.storedSessionId == state.chat }?.title?.takeIf { it.isNotBlank() }
                            ?: live.rows[state.chat]?.title?.takeIf { it.isNotBlank() }
                        val liveRow = live.rows[state.chat]
                        val openMatches = chat?.storedSessionId == state.chat
                        val profile = when {
                            openMatches -> openProfile
                            liveRow != null -> liveRow.profile
                            else -> null
                        }
                        val profileKnown = openMatches || (liveRow != null && (client.sessionAuthority || liveRow.profile != null))
                        Update(gateway, state.chat, title, state, waits[state.chat] == Waiting.Approval, appearanceRevision, profile, profileKnown)
                            .also { lastActive = it }
                    }.onStart { emit(null) }
                }
                .distinctUntilChanged()
                .combine(visibility.visible) { update, visible -> update to visible }
                .collect { (update, visible) ->
                    val phase = update?.let { if (it.state != null) LivePhase.Working else LivePhase.Idle }
                    val step = lifecycle.step(phase, update?.gateway, visible, notifications.canPost)
                    if (step.resetDismissal) notifications.resetLiveUpdateDismissal()
                    when (step.action) {
                        LiveAction.End -> notifications.endLiveUpdate()
                        LiveAction.Hide -> notifications.hideLiveUpdate()
                        LiveAction.Post -> update?.let {
                            notifications.postLiveUpdate(
                                it.state,
                                it.chat,
                                it.title,
                                it.approval,
                                bots,
                                gatewayUrl = it.gateway,
                                profile = it.profile,
                                profileKnown = it.profileKnown,
                            )
                        }
                    }
                }
        }
    }

    private data class Update(
        val gateway: String,
        val chat: String,
        val title: String?,
        val state: LiveUpdateState?,
        val approval: Boolean,
        val appearanceRevision: Long,
        val profile: String?,
        val profileKnown: Boolean,
    )
}
