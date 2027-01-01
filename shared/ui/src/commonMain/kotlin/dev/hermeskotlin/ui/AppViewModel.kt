package dev.hermeskotlin.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.backup.GatewayBackups
import dev.hermeskotlin.ui.backup.BackupOffers
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotSession
import dev.hermeskotlin.core.cache.OfflineCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import dev.hermeskotlin.ui.chat.BotIdentity
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatLink
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.chat.ComposeDraft
import dev.hermeskotlin.core.chat.DraftStart
import dev.hermeskotlin.core.chat.LastChat
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.AccessTokens
import dev.hermeskotlin.core.gateway.ClientCertAliases
import dev.hermeskotlin.core.gateway.GatewayFailover
import dev.hermeskotlin.core.gateway.GatewayList
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.inbox.InboxStore
import dev.hermeskotlin.ui.inbox.ReportChat
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.sessions.SessionProfileLookup
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.sessions.resolveSessionProfile
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.startProject
import dev.hermeskotlin.core.settings.withLastProject
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.TimeoutCancellationException
import dev.hermeskotlin.core.push.PushSetup
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.ui.chat.ChatTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.getString

/** Why the sign-in page opened on its own; the page words it. */
enum class SignInNotice { SessionExpired }

/** Why a call from a shortcut didn't start; the dialog words it. */
sealed interface CallError {
    data object InvalidTarget : CallError
    data object BotUnavailable : CallError

    /** The target's chat didn't load: [detail] is the gateway's reason, empty when it gave none. */
    data class OpenFailed(val detail: String) : CallError
    data object BotUnreachable : CallError

    /** Anything else: [message] as the error said it, null when it said nothing. */
    data class Failed(val message: String?) : CallError
}

/** A call target that can't be used, as [CallError] says. */
private class CallTargetException(val error: CallError) : Exception()

sealed interface Route {
    data object Loading : Route

    /** Enter a gateway address. [canCancel] when another gateway is saved to go back to. */
    data class Connect(val canCancel: Boolean = false) : Route

    /** Sign in to [gateway]. [adding] when it was just entered on [Connect], which Back returns to. */
    data class SignIn(val gateway: SavedGateway, val notice: SignInNotice? = null, val adding: Boolean = false) : Route

    /** The signed-in home: one chat (stored, or new when `target.storedSessionId` is null) with the sessions sidebar beside it. */
    data class Chat(val target: ChatTarget) : Route {
        val gateway: SavedGateway get() = target.gateway
    }
}

/**
 * The app moved from [from] to [to], another address for the same machine, because [from] stopped answering; [id]
 * tells one move from the next.
 */
data class FailoverNotice(val from: String, val to: String, val id: Long)

/** The saved gateways to switch between, and which of them still hold a session (switch without signing in). */
data class GatewayChoices(val list: GatewayList = GatewayList(), val signedIn: Set<String> = emptySet())

/**
 * The profile to open a chat of [owner]'s (a profile name, `default` the default one) in: none named (null) when the
 * chats are on the launch profile and [owner] is it, so the chat is one of theirs as any other; else [owner] by name.
 * [launch] is the launch profile when the gateway said which; when it didn't, [owner] is named rather than guessed.
 */
fun reportChatProfile(owner: String, chatsProfile: String?, launch: String?): String? =
    if (chatsProfile == null && launch != null && owner == launch) null else owner

/** Top-level flow: pick gateway → sign in → chat, reopening where the user left off. Owns the gateway connection lifecycle. */
class AppViewModel(
    private val gateways: GatewayRepository,
    private val auth: AuthApi,
    private val connection: GatewayConnection,
    private val lastChats: LastChatStore,
    private val host: ChatHost,
    private val profiles: ProfileStore,
    private val links: ChatLinks,
    private val botChats: BotChats,
    private val push: PushSetup,
    private val access: AccessTokens,
    private val settings: SettingsStore,
    private val sessions: SessionsApi,
    private val botsApi: BotsApi,
    /** The chats saved on this device, which go with signing out. */
    private val cache: OfflineCache? = null,
    /** Where the user last looked in each chat, so one opened from a notification starts at its new messages. */
    private val seen: SeenStore? = null,
    /** Each gateway's Inbox kept on the phone, which goes with the gateway. */
    private val inbox: InboxStore? = null,
    /** The backups kept on gateways, asked after a sign-in whether one is there to restore. */
    private val backups: GatewayBackups? = null,
    /** When to move to another address for the same machine. */
    private val failover: GatewayFailover = GatewayFailover(),
    /** Aliases picked on the Connect screen before their gateway is saved; saved gateways carry their own. */
    private val certs: ClientCertAliases,
    /** Profiles directory, used to locate a session's profile when an external link does not carry one. */
    private val profilesApi: ProfilesApi? = null,
) : ViewModel() {

    /** The offer to restore a backup found on the gateway just signed in to. */
    val backupOffers = BackupOffers(
        viewModelScope,
        find = { backups?.offer(it) },
        remember = { backups?.rememberOffered(it) },
    )

    private val _route = MutableStateFlow<Route>(Route.Loading)
    val route: StateFlow<Route> = _route.asStateFlow()

    private val _chatsProfile = MutableStateFlow<String?>(null)

    /**
     * The profile picked for chats (null: the launch profile). A bot's chat runs in the bot's own profile
     * without changing this, so the chat list and the next new chat stay where they were.
     */
    val chatsProfile: StateFlow<String?> = _chatsProfile.asStateFlow()

    // Bumped when a sign-in or sign-out changes which gateways hold a session; the list alone doesn't show it.
    private val sessionsChanged = MutableStateFlow(0)

    val gatewayChoices: StateFlow<GatewayChoices> = combine(gateways.list, sessionsChanged) { list, _ ->
        GatewayChoices(list, list.gateways.filter { auth.hasStoredSession(it.gatewayUrl) }.mapTo(mutableSetOf()) { it.url })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, GatewayChoices())

    private var newChatCount = 0L

    private val _failedOver = MutableStateFlow<FailoverNotice?>(null)

    /** The last move to another address for the same machine, until it's been shown. */
    val failedOver: StateFlow<FailoverNotice?> = _failedOver.asStateFlow()
    // A move to another gateway under way, the user's or the app's own: the latest one wins.
    private var switching: Job? = null
    // Non-cancellable gateway transitions (sign-out, removal, sign-in, profile switch) that suppress new failovers.
    private var transitions = 0
    private var failovers = 0L

    fun dismissFailover() {
        _failedOver.value = null
    }
    private var shownCallTarget: ChatTarget? = null

    /** Present each call once; rotation and unread-position updates keep later UI state. */
    internal fun consumeCallNavigation(target: ChatTarget): Boolean {
        if (target.draft?.start != DraftStart.VoiceChat || shownCallTarget?.sameChatIdentity() == target.sameChatIdentity()) return false
        shownCallTarget = target
        return true
    }

    private var callBotTarget: ChatTarget? = null
    private var initialCallBotChat: String? = null

    /** Keep the pre-call roster from redirecting a resolved call; later bot chat moves still follow. */
    internal fun shouldFollowBotChat(target: ChatTarget, canonical: BotSession?): Boolean {
        if (target.draft?.start != DraftStart.VoiceChat) return true
        if (callBotTarget?.sameChatIdentity() != target.sameChatIdentity()) {
            callBotTarget = target
            initialCallBotChat = null
        }
        if (initialCallBotChat == null) initialCallBotChat = canonical?.openId
        return canonical?.openId != initialCallBotChat && canonical?.isChat(target.storedSessionId) != true
    }

    private var callJob: Job? = null
    private var callGeneration = 0L
    private val _callError = MutableStateFlow<CallError?>(null)
    val callError: StateFlow<CallError?> = _callError.asStateFlow()
    private val _openingCall = MutableStateFlow(false)
    val openingCall: StateFlow<Boolean> = _openingCall.asStateFlow()

    private val _openingLink = MutableStateFlow(false)

    /** A tapped notification or external link is resolving before the route moves to its chat. */
    val openingLink: StateFlow<Boolean> = _openingLink.asStateFlow()

    /** A share from another app waiting for its chat: the screen offers the open chats and a new one. */
    private val _sharePicker = MutableStateFlow<ComposeDraft?>(null)
    val sharePicker: StateFlow<ComposeDraft?> = _sharePicker.asStateFlow()

    /**
     * Sends the waiting share into the chat [storedSessionId], opened with it in the composer; [readUpTo] places its
     * "New messages" line, as from the list. The share goes once: a second tap finds none waiting.
     */
    fun shareInto(storedSessionId: String, title: String?, readUpTo: Double? = null) {
        val draft = _sharePicker.getAndUpdate { null } ?: return
        openSession(storedSessionId, title, readUpTo, draft = draft)
    }

    /** Sends the waiting share into a new chat, once. */
    fun shareToNewChat() {
        val draft = _sharePicker.getAndUpdate { null } ?: return
        newChat(draft)
    }

    /** Drops the waiting share: nothing opens, as a share cancelled in the share sheet. */
    fun dismissShare() {
        _sharePicker.value = null
    }

    fun dismissCallError() { _callError.value = null }
    /** Cancels target resolution before any voice request is handed to the chat. */
    fun cancelPendingCall() {
        callGeneration++
        callJob?.cancel()
        _openingCall.value = false
        dismissCallError()
    }

    init {
        viewModelScope.launch {
            // Before anything connects: drops tokens entered for an address that was tested but never signed in to.
            forgetUnusedAccessTokens()
            val list = gateways.all()
            val saved = list.current ?: list.primary?.also { gateways.select(it.url) }
            _route.value = when {
                saved == null -> Route.Connect()
                auth.hasStoredSession(saved.gatewayUrl) -> home(saved).also { connection.start(saved.gatewayUrl) }
                else -> Route.SignIn(saved)
            }
        }
        viewModelScope.launch {
            connection.state.collect { state ->
                if (state is ConnectionState.SessionExpired) onSessionExpired()
                // One move at a time; the next waits for the new address's own misses, and none starts while
                // another gateway transition is in progress.
                if (switching?.isActive == true || transitions > 0) return@collect
                val current = signedInGateway()
                val choices = gatewayChoices.value
                val target = failover.next(state, current, choices.list) { it.url in choices.signedIn } ?: return@collect
                if (current != null) switching = viewModelScope.launch { failOver(current, target) }
            }
        }
        // An offer is for the gateway whose chats are open: switching away or signing out drops it.
        viewModelScope.launch {
            _route.collect { route -> backupOffers.gatewayChanged((route as? Route.Chat)?.gateway?.gatewayUrl) }
        }
        viewModelScope.launch {
            _route.collect {
                if (_openingCall.value || _callError.value != null) cancelPendingCall()
            }
        }
        // A tapped notification names its chat; open it once signed in (it waits through Loading).
        viewModelScope.launch {
            combine(links.pending, _route) { link, route -> link?.takeIf { route is Route.Chat } }
                .filterNotNull()
                .collect { link ->
                    links.consume(link)
                    if (!link.current()) return@collect
                    _openingLink.value = true
                    try {
                        handleLink(link)
                    } finally {
                        _openingLink.value = false
                    }
                }
        }
    }

    private data class GatewayResolution(val gateway: SavedGateway, val switchNeeded: Boolean)

    private suspend fun resolveLinkGateway(gatewayUrl: String?, current: SavedGateway): GatewayResolution? {
        if (gatewayUrl.isNullOrBlank()) return GatewayResolution(current, switchNeeded = false)
        val wanted = GatewayUrl.parseOrNull(gatewayUrl)?.value ?: gatewayUrl
        if (wanted == current.gatewayUrl.value) return GatewayResolution(current, switchNeeded = false)
        val list = gateways.all()
        val matched = list.find(gatewayUrl) ?: list.gateways.firstOrNull { it.gatewayUrl.value == wanted } ?: return null
        val currentSaved = list.find(current.url) ?: current
        if (currentSaved.group != null && matched.group == currentSaved.group) {
            return GatewayResolution(current, switchNeeded = false)
        }
        return GatewayResolution(matched, switchNeeded = true)
    }

    private suspend fun resolveLinkProfile(gateway: SavedGateway, sessionId: String, preferred: String?): String? {
        val api = profilesApi ?: return preferred
        val lookup = withTimeoutOrNull(PROFILE_RESOLVE_TIMEOUT_MS) {
            resolveSessionProfile(sessions, api, gateway.gatewayUrl, sessionId, preferred)
        }
        return (lookup as? SessionProfileLookup.Found)?.profile ?: preferred
    }

    private suspend fun handleLink(link: ChatLink) {
        cancelPendingCall()
        val generation = callGeneration
        if (link.draft?.start == DraftStart.VoiceChat) {
            openDefaultCall()
            return
        }
        val startRoute = _route.value as? Route.Chat ?: return
        val currentGateway = startRoute.gateway
        val bot = link.bot
        val stored = link.storedSessionId
        if (bot == null && stored == null) {
            if (link.chooseTarget) _sharePicker.value = link.draft else newChat(link.draft)
            return
        }
        val resolvedGateway = resolveLinkGateway(link.gatewayUrl, currentGateway) ?: return
        if (generation != callGeneration || !link.current()) return
        val targetGateway = resolvedGateway.gateway
        val switchNeeded = resolvedGateway.switchNeeded
        if (switchNeeded && !auth.hasStoredSession(targetGateway.gatewayUrl)) {
            if (_route.value != startRoute) return
            userMoved()
            failover.reset()
            open(targetGateway)
            return
        }
        val targetGatewayProfile = if (switchNeeded) profiles.get(targetGateway.gatewayUrl) else currentProfile()
        if (generation != callGeneration || !link.current()) return

        if (bot != null) {
            val readUpTo = stored?.let { lastLookOn(targetGateway, it, profile = bot) }
            if (generation != callGeneration || !link.current()) return
            if (switchNeeded) {
                val name = link.title?.takeIf { it.isNotBlank() } ?: Bot(name = bot).label
                userMoved()
                failover.reset()
                if (stored != null) {
                    val target = ChatTarget(
                        targetGateway,
                        stored,
                        name,
                        profile = bot,
                        bot = BotIdentity(bot, name, chatsProfile = targetGatewayProfile),
                        draft = link.draft,
                        readUpTo = readUpTo,
                    )
                    open(targetGateway, target = target, stillOn = startRoute)
                } else if (open(targetGateway, stillOn = startRoute) && generation == callGeneration && link.current()) {
                    openBotLink(bot, link.title, null, link.draft, readUpTo)
                }
            } else {
                openBotLink(bot, link.title, stored, link.draft, readUpTo)
            }
            return
        }

        val sessionId = stored ?: return
        val targetProfile = if (link.profileKnown) {
            link.profile
        } else {
            resolveLinkProfile(targetGateway, sessionId, preferred = targetGatewayProfile)
        }
        if (generation != callGeneration || !link.current()) return
        val readUpTo = lastLookOn(targetGateway, sessionId, targetProfile)
        if (generation != callGeneration || !link.current()) return
        val title = link.title ?: getString(Res.string.app_chat_fallback_title)
        if (switchNeeded) {
            userMoved()
            failover.reset()
            open(
                targetGateway,
                target = ChatTarget(targetGateway, sessionId, title, profile = targetProfile, readUpTo = readUpTo),
                stillOn = startRoute,
            )
            return
        }
        val currentRoute = _route.value as? Route.Chat ?: return
        val openTarget = currentRoute.target
        val sameOpenChat = openTarget.gateway.url == targetGateway.url &&
            openTarget.storedSessionId == sessionId &&
            openTarget.profile == targetProfile &&
            openTarget.bot == null
        if (sameOpenChat) {
            // Usually the notification is for the chat left open: the reply came in while away.
            // It stays open, with the line placed from the last look; retry if it previously failed.
            _route.value = Route.Chat(openTarget.copy(readUpTo = readUpTo))
            val live = host.session.value?.takeIf {
                it.gateway == targetGateway.gatewayUrl && it.profile == targetProfile && it.state.value.storedSessionId == sessionId
            }
            if (live != null && (live.state.value.historyError != null || live.state.value.attachment is Attachment.Failed)) {
                live.retry()
            }
        } else {
            openSession(sessionId, title, readUpTo, profile = targetProfile)
        }
    }

    /** Resolve before handing voice to the existing chat-opening flow; never call a fallback destination. */
    private fun openDefaultCall() {
        val route = _route.value as? Route.Chat ?: return
        dismissCallError()
        val generation = ++callGeneration
        _openingCall.value = true
        callJob = viewModelScope.launch {
            try {
                val target = settings.settings.filterNotNull().first().callTargets[route.gateway.url] ?: CallTarget()
                if (!target.valid) throw CallTargetException(CallError.InvalidTarget)
                val (bot, id) = if (target.profile != null) {
                    withTimeout(15_000) {
                        connection.state.first { it is ConnectionState.Connected }
                        if (_route.value !== route || generation != callGeneration) throw CancellationException()
                        val bot = botsApi.roster().bots.firstOrNull { it.name == target.profile }
                            ?: throw CallTargetException(CallError.BotUnavailable)
                        bot to botChats.open(bot)
                    }
                } else null to target.sessionId
                if (id != null) {
                    val page = sessions.messages(route.gateway.gatewayUrl, id, limit = 1, profile = target.profile)
                    if (page !is ApiResult.Success) throw CallTargetException(CallError.OpenFailed(page.errorMessage.orEmpty()))
                }
                if (_route.value !== route || generation != callGeneration) return@launch
                val profile = target.profile ?: currentProfile().takeIf { target.sessionId == null }
                val chat = newChatTarget(route.gateway, profile).copy(
                    // A new chat has no title: the chat names it, in the app's language.
                    storedSessionId = id, title = bot?.label ?: if (id == null) null else target.label,
                    draft = ComposeDraft(start = DraftStart.VoiceChat),
                    bot = bot?.let { BotIdentity(it.name, it.label, chatsProfile = currentProfile()) },
                )
                _route.value = Route.Chat(chat)
            } catch (_: TimeoutCancellationException) {
                if (_route.value === route && generation == callGeneration) _callError.value = CallError.BotUnreachable
            } catch (e: CancellationException) {
                throw e
            } catch (e: CallTargetException) {
                if (_route.value === route && generation == callGeneration) _callError.value = e.error
            } catch (e: Exception) {
                if (_route.value === route && generation == callGeneration) _callError.value = CallError.Failed(e.message)
            } finally {
                if (generation == callGeneration) _openingCall.value = false
            }
        }
    }

    /** An address entered on [Route.Connect]: a saved gateway that still holds a session opens right away. */
    fun onGatewayChosen(gateway: SavedGateway) {
        cancelPendingCall()
        userMoved()
        launchTransition {
            val saved = gateways.all().find(gateway.url)
            if (saved != null && auth.hasStoredSession(saved.gatewayUrl)) open(saved)
            else _route.value = Route.SignIn(saved ?: gateway, adding = true)
        }
    }

    /** Saves [gateway] (adding it, if new) as the current one and opens its chats. */
    fun onSignedIn(gateway: SavedGateway) {
        cancelPendingCall()
        userMoved()
        launchTransition {
            if (signedInGateway()?.url != gateway.url) host.close()
            val saved = gateways.save(gateway)
            // The Connect-screen pick is persisted on the gateway now, and the add flow is over: drop every
            // pending pick so none shadows a saved gateway's certificate.
            certs.clear()
            if (saved.clientCertAlias != null) certs.changed(saved.gatewayUrl.host)
            sessionsChanged.update { it + 1 }
            connection.start(saved.gatewayUrl)
            _route.value = home(saved)
            // Only here, after a sign-in: a reconnect or a switch to a gateway still signed in to never asks.
            backupOffers.signedIn(saved.gatewayUrl)
        }
    }

    /**
     * A backup was restored on [Route.Connect] with nothing saved before it: its gateways are saved now, signed
     * out, so the app moves on to the sign-in of the primary one, where Change gateway lists the others.
     */
    fun onBackupRestored() {
        if (_route.value != Route.Connect()) return
        viewModelScope.launch {
            val list = gateways.all()
            val saved = list.current ?: list.primary?.also { gateways.select(it.url) } ?: return@launch
            if (_route.value == Route.Connect()) _route.value = Route.SignIn(saved)
        }
    }

    /** Leaves for [Route.Connect] to enter another gateway; the current one stays saved and signed in. */
    fun addGateway() {
        cancelPendingCall()
        userMoved()
        launchTransition { _route.value = Route.Connect(canCancel = gateways.current() != null) }
    }

    /** Back from adding a gateway to the current one. */
    fun cancelAddGateway() {
        cancelPendingCall()
        userMoved()
        launchTransition {
            // A pick for the address abandoned would otherwise shadow saved gateways on its host until restart.
            certs.clear()
            val current = gateways.current() ?: return@launchTransition
            _route.value = if (auth.hasStoredSession(current.gatewayUrl)) home(current).also { connection.start(current.gatewayUrl) }
            else Route.SignIn(current)
        }
    }

    /** A notification leaves gateway-add for its still-owned live target, without reloading a remembered chat. */
    fun returnToChat(source: ChatSession, target: ChatTarget): Boolean {
        val route = _route.value
        if ((route as? Route.Connect)?.canCancel != true) return false
        if (host.session.value !== source || host.ownerVersion.value != source.ownerVersion ||
            source.gateway != target.gateway.gatewayUrl || source.profile != target.profile) return false
        cancelPendingCall()
        certs.clear()
        _route.value = Route.Chat(target)
        return true
    }

    /**
     * Makes [gateway] the current one: its chats when it still holds a session, else its sign-in. With [fresh], a new
     * chat there rather than the one the user left off in (switched from an empty chat, to start one there).
     */
    fun switchGateway(gateway: SavedGateway, fresh: Boolean = false) {
        cancelPendingCall()
        userMoved()
        if (gateway.url == signedInGateway()?.url) return
        // The user's own pick: addresses the app moved away from may be moved to again.
        failover.reset()
        switching = viewModelScope.launch { open(gateway, fresh) }
    }

    fun setPrimaryGateway(gateway: SavedGateway) {
        viewModelScope.launch { gateways.setPrimary(gateway.url) }
    }

    fun renameGateway(gateway: SavedGateway, name: String) {
        viewModelScope.launch { gateways.rename(gateway.url, name) }
    }

    /** Saves [gateway] as the same machine as [other], which the app moves to when it stops answering; null for none. */
    fun setSameMachine(gateway: SavedGateway, other: SavedGateway?) {
        viewModelScope.launch { gateways.setGroup(gateway.url, other?.url) }
    }

    /** Picks the client certificate to present to [gateway]; a null [alias] goes back to presenting none. */
    fun setClientCert(gateway: SavedGateway, alias: String?) {
        viewModelScope.launch {
            gateways.setClientCert(gateway.url, alias)
            // Saved gateways carry their own alias: a pending pick for the host would shadow this one (and the
            // other gateways there). Dropping it also tells the engine to stop reusing connections to the host.
            certs.set(gateway.gatewayUrl.host, null)
        }
    }

    /** Signs out of [gateway] and forgets it; removing the current one moves to the primary (or to [Route.Connect]). */
    fun removeGateway(gateway: SavedGateway) {
        if (gateway.url == currentGateway()?.url) cancelPendingCall()
        // Cancels any in-flight failover, including one moving to the gateway being removed.
        userMoved()
        launchTransition {
            // First, so the chats go even if what follows waits on an unreachable gateway and the app is closed.
            cache?.forgetGateway(gateway.gatewayUrl)
            val wasCurrent = currentGateway()?.url == gateway.url || gateways.current()?.url == gateway.url
            if (wasCurrent) {
                // While the socket is still up: the gateway forgets this phone's push identity.
                push.forget()
                connection.stop()
                host.close()
            }
            auth.signOut(gateway.gatewayUrl)
            // Again: a list read that was under way may have saved itself since.
            cache?.forgetGateway(gateway.gatewayUrl)
            gateways.remove(gateway.url)
            // The saved alias goes with the gateway: no connection made with it is reused.
            if (gateway.clientCertAlias != null) certs.changed(gateway.gatewayUrl.host)
            inbox?.forget(gateway.gatewayUrl.value)
            forgetUnusedAccessTokens()
            sessionsChanged.update { it + 1 }
            if (wasCurrent) {
                val next = gateways.all().primary
                if (next == null) _route.value = Route.Connect() else open(next)
            }
        }
    }

    /** An Access token belongs to a host: it stays while a saved gateway uses that host, and goes with the last one. */
    private suspend fun forgetUnusedAccessTokens() {
        access.retainOnly(gateways.all().gateways.map { it.gatewayUrl.host })
    }

    /** Opens a stored chat; [readUpTo] is how far it had been read, when it has new messages since. */
    fun openSession(
        sessionId: String,
        title: String?,
        readUpTo: Double? = null,
        draft: ComposeDraft? = null,
        profile: String? = currentProfile(),
    ) {
        cancelPendingCall()
        val gateway = signedInGateway() ?: return
        _route.value = Route.Chat(ChatTarget(gateway, sessionId, title, profile = profile, readUpTo = readUpTo, draft = draft))
    }

    /** Reopens [sessionId] in [profile] after a not-found retry locates the chat in another profile. */
    fun openSessionInProfile(sessionId: String, title: String?, profile: String?) {
        openSession(sessionId, title, profile = profile)
    }

    /**
     * A new chat in the picked profile; [draft] fills its composer (shared from another app, a shortcut).
     * [cwd] is the folder it runs in, when it starts in a project.
     */
    fun newChat(draft: ComposeDraft? = null, cwd: String? = null, picked: Boolean = cwd != null) {
        cancelPendingCall()
        val gateway = signedInGateway() ?: return
        val profile = currentProfile()
        // [picked]: started in a project on purpose (the list's, Home included). The next new chat starts there too.
        if (picked) rememberProject(gateway, profile, cwd)
        if (!picked && settings.settings.value == null) {
            // Opened from a share or a shortcut at launch, before the settings are read: wait for them, so the chat
            // starts in the last project. Moved once open, a draft that sends itself would already be on its way.
            viewModelScope.launch {
                val read = settings.settings.filterNotNull().first()
                _route.value = Route.Chat(freshChat(gateway, profile, read).copy(draft = draft))
            }
            return
        }
        val target = if (picked) newChatTarget(gateway, profile).copy(cwd = cwd) else freshChat(gateway, profile)
        _route.value = Route.Chat(target.copy(draft = draft))
    }

    /**
     * Moves the open new chat, while nothing has been sent in it, to the project in [cwd] (null: none), picked on
     * its greeting. The next new chat starts there too. What's typed in it stays.
     */
    fun pickProject(cwd: String?) {
        val target = (_route.value as? Route.Chat)?.target ?: return
        if (target.storedSessionId != null || target.bot != null || !unstarted()) return
        rememberProject(target.gateway, target.profile, cwd)
        if (target.cwd == cwd) return
        cancelPendingCall()
        // The draft it opened with is in the composer already; given again, it would be put there twice.
        _route.value = Route.Chat(target.copy(cwd = cwd, draft = null))
    }

    private fun rememberProject(gateway: SavedGateway, profile: String?, cwd: String?) {
        val remember = { settings.update { it.withLastProject(gateway.gatewayUrl, profile, cwd) } }
        if (settings.settings.value != null) return remember()
        // Not before the stored settings are read: a change made then would replace them all.
        viewModelScope.launch {
            settings.settings.filterNotNull().first()
            remember()
        }
    }

    /**
     * On launch the settings may still be being read, so the new chat [opened] opens at once and moves to the
     * project they name once they're in, if it's still the one on screen.
     */
    private fun startWhenRead(opened: ChatTarget) {
        viewModelScope.launch {
            val project = settings.settings.filterNotNull().first().startProject(opened.gateway.gatewayUrl, opened.profile) ?: return@launch
            val route = _route.value as? Route.Chat ?: return@launch
            if (route.target == opened && unstarted()) _route.value = Route.Chat(opened.copy(cwd = project))
        }
    }

    /**
     * The open new chat hasn't begun on the gateway (or isn't open in the host yet), so it can still move to another
     * project; once its first send is under way, moving it would open another chat in its place.
     */
    private fun unstarted(): Boolean = host.session.value?.unstarted != false

    /** A new chat on [gateway] in [profile], in the project the last one was started in. */
    private fun freshChat(gateway: SavedGateway, profile: String?, settings: AppSettings? = this.settings.settings.value): ChatTarget =
        newChatTarget(gateway, profile).copy(cwd = settings?.startProject(gateway.gatewayUrl, profile))

    /**
     * A chat about an Inbox report ([chat]): the run's own stored chat, or a new one that starts with the report.
     * Either is in the profile whose cron job ran, which [reportChatProfile] names as the app does ([launch] is the
     * gateway's launch profile, when it said). False, opening nothing, when the report is another gateway's: the
     * app moved on while it was being fetched.
     */
    fun openReportChat(chat: ReportChat, launch: String? = null): Boolean {
        val gateway = signedInGateway()?.takeIf { it.gatewayUrl.value == chat.gatewayUrl } ?: return false
        // As every other way into a chat: a call still being looked up goes, spinner and all.
        cancelPendingCall()
        val profile = reportChatProfile(chat.profile, currentProfile(), launch)
        val open = (_route.value as? Route.Chat)?.target
        val stored = chat.storedSessionId
        _route.value = when {
            stored == null -> Route.Chat(newChatTarget(gateway, profile).copy(draft = chat.draft))
            // Already open: it stays as it is, draft and place and all.
            open != null && open.storedSessionId == stored && open.profile == profile -> return true
            else -> Route.Chat(ChatTarget(gateway, stored, chat.title, profile = profile))
        }
        return true
    }

    /** Opens [bot]'s conversation [storedSessionId] that isn't its Bot Chat, in the bot's profile. */
    fun openBotSession(bot: Bot, storedSessionId: String, title: String) {
        cancelPendingCall()
        val gateway = signedInGateway() ?: return
        _route.value = Route.Chat(ChatTarget(gateway, storedSessionId, title, profile = bot.name))
    }

    /** A new throwaway chat with [bot], apart from its permanent one. */
    fun newBotChat(bot: Bot) {
        cancelPendingCall()
        val gateway = signedInGateway() ?: return
        _route.value = Route.Chat(newChatTarget(gateway, bot.name))
    }

    /**
     * Opens [bot]'s permanent chat, the stored session [storedSessionId], in the bot's own profile; [readUpTo] is
     * how far it had been read, when it has new messages since. With [preferLocalRead], an unconfirmed local
     * gateway-clock read outranks a lagging positive shared watermark.
     */
    fun openBotChat(
        bot: Bot,
        storedSessionId: String,
        readUpTo: Double? = null,
        preferLocalRead: Boolean = false,
    ) {
        cancelPendingCall()
        val gateway = signedInGateway() ?: return
        _route.value = Route.Chat(botChatTarget(gateway, storedSessionId, bot.name, bot.label).copy(
            readUpTo = readUpTo, preferLocalRead = preferLocalRead,
        ))
    }

    /**
     * A bot's chat asked for from outside (notification, shortcut, link). With a known [storedSessionId] it
     * opens at once and is then checked against the gateway; without one it's looked up first, safely.
     * [draft] (a share to the bot) goes into its composer, after what the user had typed there.
     */
    private fun openBotLink(bot: String, label: String?, storedSessionId: String?, draft: ComposeDraft? = null, readUpTo: Double? = null) {
        val route = _route.value as? Route.Chat ?: return
        val gateway = route.gateway
        val name = label?.takeIf { it.isNotBlank() } ?: Bot(name = bot).label
        if (storedSessionId != null) {
            _route.value = Route.Chat(botChatTarget(gateway, storedSessionId, bot, name, draft).copy(readUpTo = readUpTo).also(::followBotChat))
            return
        }
        // A newer shortcut or chat selection supersedes this link, even while waiting to reconnect.
        val generation = callGeneration
        fun current(): Boolean {
            if (generation != callGeneration) return false
            val now = _route.value as? Route.Chat ?: return false
            // Startup can restore a project or follow a compressed bot chat without a new user choice.
            return now === route ||
                (route.target.nonce != 0L && now.target == route.target.copy(cwd = now.target.cwd)) ||
                (route.target.bot != null && now.target == route.target.copy(storedSessionId = now.target.storedSessionId))
        }
        viewModelScope.launch {
            connection.state.first { it is ConnectionState.Connected }
            if (!current()) return@launch
            val id = try {
                botChats.open(Bot(name = bot))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (!current()) return@launch
            when {
                id != null -> _route.value = Route.Chat(botChatTarget(gateway, id, bot, name, draft))
                // A share to a bot that's gone (an old shortcut) isn't lost: it waits in a new chat instead,
                // which says so, since a send from there goes to the profile's own assistant, not the bot.
                draft != null -> newChat(draft.withNotice(getString(Res.string.app_share_bot_gone, name)))
            }
        }
    }

    private fun botChatTarget(gateway: SavedGateway, storedSessionId: String, name: String, label: String, draft: ComposeDraft? = null) =
        ChatTarget(gateway, storedSessionId, label, profile = name, bot = BotIdentity(name, label, chatsProfile = currentProfile()), draft = draft)

    /**
     * A bot's chat reopened from a past launch may have moved on since (`/compress` continues it in a new
     * session), so ask the gateway where it lives now and follow it. The remembered id counts as proof the
     * bot has a chat, so an unsure answer never starts a second one; it just leaves the chat as it was.
     */
    private fun followBotChat(target: ChatTarget) {
        val bot = target.bot ?: return
        val stored = target.storedSessionId ?: return
        viewModelScope.launch {
            connection.state.first { it is ConnectionState.Connected }
            val live = try {
                botChats.open(Bot(name = bot.name, canonicalSession = BotSession(id = stored)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            if (live != stored && (_route.value as? Route.Chat)?.target == target) {
                _route.value = Route.Chat(target.copy(storedSessionId = live))
            }
        }
    }

    /**
     * Switches to [profile] (null: the launch profile) and back to where the user left off in it,
     * since its chats, memory and model are its own. With [fresh], to a new chat in it instead.
     */
    fun switchProfile(profile: String?, fresh: Boolean = false) {
        cancelPendingCall()
        userMoved()
        val gateway = signedInGateway() ?: return
        if (profile == currentProfile()) return
        launchTransition {
            profiles.set(gateway.gatewayUrl, profile)
            host.invalidateOwner()
            _route.value = home(gateway, fresh)
        }
    }

    /** The dashboard rejected our cookies (socket or REST): back to sign-in with a notice. */
    fun onSessionExpired() {
        cancelPendingCall()
        userMoved()
        val gateway = signedInGateway() ?: return
        connection.stop()
        host.close()
        _route.value = Route.SignIn(gateway, notice = SignInNotice.SessionExpired)
    }

    /** Signs out of the current gateway; it stays saved, so signing in again (or switching away) is one step. */
    fun signOut() {
        cancelPendingCall()
        userMoved()
        val gateway = currentGateway() ?: return
        // A share waiting for its chat was for this account's chats.
        _sharePicker.value = null
        launchTransition {
            // First, so the chats go even if what follows waits on an unreachable gateway and the app is closed.
            cache?.forgetGateway(gateway.gatewayUrl)
            // While the socket is still up: the gateway forgets this phone's push identity.
            push.forget()
            connection.stop()
            host.close()
            auth.signOut(gateway.gatewayUrl)
            // Again: a list read that was under way may have saved itself since.
            cache?.forgetGateway(gateway.gatewayUrl)
            sessionsChanged.update { it + 1 }
            _route.value = Route.SignIn(gateway)
        }
    }

    /** System back. Returns false when there is nowhere to go back to (let the platform close the app). */
    fun back(): Boolean {
        val route = _route.value
        when {
            route is Route.SignIn && route.adding -> addGateway()
            route is Route.Connect && route.canCancel -> cancelAddGateway()
            else -> return false
        }
        return true
    }

    /** The user went somewhere themselves: a move to another gateway the app had begun on its own goes no further. */
    private fun userMoved() {
        switching?.cancel()
    }

    /** Runs a gateway transition while keeping automatic failover from starting concurrently. */
    private fun launchTransition(block: suspend () -> Unit) {
        transitions++
        viewModelScope.launch {
            try {
                block()
            } finally {
                transitions--
            }
        }
    }

    /**
     * [from] stopped answering: moves to [to], an address for the same machine, through the same path as a switch, so
     * late answers from [from] go as they do then. The machine is the same, so are its profiles and chats: the user
     * stays in the chat on screen, in its own profile, and the chat list stays on the profile it was on.
     */
    private suspend fun failOver(from: SavedGateway, to: SavedGateway) {
        cancelPendingCall()
        while (true) {
            val route = (_route.value as? Route.Chat)?.takeIf { it.gateway.url == from.url } ?: return
            val open = route.target
            // The chat as it is now: a new chat has its id once its first prompt went, while the route still names none.
            // When the route already names a stored chat, only read the live session if it is that same chat.
            val live = host.session.value
                ?.takeIf { it.gateway == from.gatewayUrl && it.profile == open.profile && it.ownerVersion == host.ownerVersion.value }
                ?.state?.value?.takeIf { if (open.storedSessionId != null) it.storedSessionId == open.storedSessionId else it.hasConversation }
            val stored = live?.storedSessionId ?: open.storedSessionId
            val title = live?.title ?: open.title
            profiles.set(to.gatewayUrl, currentProfile())
            if (stored != null) lastChats.set(to.gatewayUrl, LastChat(stored, title, open.bot?.name, open.bot?.label), open.rememberedIn)
            // Those may have waited: if the user switched chat on this gateway meanwhile, carry the new one over;
            // if they left this gateway, stop.
            if (_route.value != route) continue
            val moved = open(
                to,
                target = open.copy(gateway = to, storedSessionId = stored, title = title, nonce = ++newChatCount, draft = null, readUpTo = null),
                stillOn = route,
            )
            if (moved) {
                _failedOver.value = FailoverNotice(from.label, to.label, ++failovers)
                return
            }
            // open() declined either because the partner went away or because the route changed mid-select.
            if (_route.value == route) return
        }
    }

    /** Opens [gateway]: [target] there when given, else what [home] picks. Returns false when [stillOn] no longer holds. */
    private suspend fun open(
        gateway: SavedGateway,
        fresh: Boolean = false,
        target: ChatTarget? = null,
        stillOn: Route? = null,
    ): Boolean {
        val signedIn = auth.hasStoredSession(gateway.gatewayUrl)
        if (stillOn != null && (!signedIn || gateways.all().find(gateway.url) == null)) return false
        val loaded = if (signedIn && target == null) loadHome(gateway, fresh) else null
        val targetChatsProfile = if (signedIn && target != null) profiles.get(gateway.gatewayUrl) else null
        if (stillOn != null && _route.value != stillOn) return false
        gateways.select(gateway.url)
        if (stillOn != null && _route.value != stillOn) {
            val from = (stillOn as? Route.Chat)?.gateway
            if (from != null && signedInGateway()?.url == from.url) gateways.select(from.url)
            return false
        }
        // Cut over only once every suspending read and write above succeeded, so cancelling an in-flight switch
        // never leaves the current chat with a stopped connection.
        connection.stop()
        host.close()
        _route.value = when {
            !signedIn -> Route.SignIn(gateway)
            target != null -> {
                _chatsProfile.value = targetChatsProfile
                Route.Chat(target.also(::followBotChat))
            }
            else -> buildHome(gateway, loaded!!)
        }
        if (signedIn) connection.start(gateway.gatewayUrl)
        return true
    }

    private data class HomeState(val profile: String?, val last: LastChat?)

    private suspend fun loadHome(gateway: SavedGateway, fresh: Boolean): HomeState {
        val profile = profiles.get(gateway.gatewayUrl)
        val last = lastChats.get(gateway.gatewayUrl, profile).takeUnless { fresh }
        return HomeState(profile, last)
    }

    private fun buildHome(gateway: SavedGateway, state: HomeState): Route.Chat {
        _chatsProfile.value = state.profile
        val bot = state.last?.bot
        val target = when {
            state.last == null -> freshChat(gateway, state.profile).also { if (settings.settings.value == null) startWhenRead(it) }
            bot != null -> botChatTarget(gateway, state.last.sessionId, bot, state.last.botLabel ?: bot)
                .copy(preferLocalRead = isDesktop).also(::followBotChat)
            else -> ChatTarget(gateway, state.last.sessionId, state.last.title, profile = state.profile)
        }
        return Route.Chat(target)
    }

    /** The last chat the user had open on [gateway] in its picked profile, or a fresh one (always, with [fresh]). */
    private suspend fun home(gateway: SavedGateway, fresh: Boolean = false): Route.Chat =
        buildHome(gateway, loadHome(gateway, fresh))

    // The nonce makes every new chat a fresh target, even right after another empty one.
    private fun newChatTarget(gateway: SavedGateway, profile: String?) =
        ChatTarget(gateway, storedSessionId = null, title = null, nonce = ++newChatCount, profile = profile)

    /**
     * How far the user had read [sessionId] in [profile], for a chat opened from a notification. A link there
     * means something came in, so the "New messages" line goes above whatever is newer than this; when
     * nothing is, there's no line.
     */
    private suspend fun lastLookOn(gateway: SavedGateway, sessionId: String, profile: String?): Double? =
        seen?.lastLook(gateway.gatewayUrl, sessionId, profile)

    private fun signedInGateway(): SavedGateway? = (_route.value as? Route.Chat)?.gateway

    private fun currentProfile(): String? = _chatsProfile.value

    private fun currentGateway(): SavedGateway? = (_route.value as? Route.SignIn)?.gateway ?: signedInGateway()

    private companion object {
        const val PROFILE_RESOLVE_TIMEOUT_MS = 4_000L
    }
}
