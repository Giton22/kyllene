package dev.hermeskotlin.android.notify

import android.content.Context
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotLook
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.bots.botLook
import dev.hermeskotlin.core.bots.forRoster
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.readableReplyText
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.HermesJson
import kotlinx.serialization.builtins.ListSerializer
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.sessions.paced
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Tells the user when a bot writes in its chat while Herald is out of sight, as a conversation
 * notification from that bot. Every bot is watched, not only the open chat ([ChatNotifier] covers that
 * one): the gateway reports chat changes (`sessions.changed`) for the bots it was asked to watch, and the
 * roster then shows which chat moved. A notification is only posted when the newest message really is the
 * bot's, never for something the user wrote on another device. Hidden bots stay quiet, as on Desktop.
 * Also keeps the launcher's bot shortcuts current. Only hears anything while the socket is up, which in
 * the background means while a turn runs or Notifications anywhere keeps Herald up (which also brings bot
 * messages through ntfy when the socket can't).
 */
class BotNotifier(
    private val context: Context,
    private val api: BotsApi,
    private val connection: GatewayConnection,
    private val visibility: AppVisibility,
    private val host: ChatHost,
    private val sessions: SessionsApi,
    private val gateways: GatewayRepository,
    private val settings: SettingsStore,
    private val notifications: ChatNotifications,
    private val wear: dev.hermeskotlin.android.wear.WearCompanion,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Mutex()

    /** Each bot's chat as last seen (which session, how many messages, the newest line), so only a change notifies. */
    private val seen = mutableMapOf<String, String>()
    private val pictures = mutableMapOf<String, ByteArray>()
    private var pictureGateway: GatewayUrl? = null
    private var roster: List<Bot> = emptyList()
    private var liveUpdateAppearance = emptyMap<String, LiveUpdateAppearance>()
    private val _liveUpdateAppearanceRevision = MutableStateFlow(0L)
    internal val liveUpdateAppearanceRevision = _liveUpdateAppearanceRevision.asStateFlow()

    /** The bot whose permanent chat [storedSessionId] is, as the last roster read knew it. */
    fun botWithChat(storedSessionId: String): Bot? =
        roster.firstOrNull { bot -> bot.canonicalSession?.let { storedSessionId == it.id || storedSessionId == it.openId } == true }

    fun picture(bot: Bot): ByteArray? =
        if (gateways.list.value.currentUrl == pictureGateway?.value) pictures[bot.name] else null

    /**
     * The bot named [name] as last seen, even before this process reached the gateway: the roster is kept
     * across restarts, so a push received off the gateway's network still shows the bot's look and name.
     */
    fun knownBot(name: String): Bot? = (roster.ifEmpty { savedRoster() }).firstOrNull { it.name == name }

    private val rosterPrefs by lazy { context.getSharedPreferences("bot_roster", Context.MODE_PRIVATE) }

    private fun savedRoster(): List<Bot> = rosterPrefs.getString(KEY_ROSTER, null)?.let {
        runCatching { HermesJson.decodeFromString(ListSerializer(Bot.serializer()), it) }.getOrNull()
    }.orEmpty().also { if (it.isNotEmpty()) updateRoster(it) }

    private fun updateRoster(bots: List<Bot>) {
        roster = bots
        // Roster order and message activity can change without changing any Live Update portrait.
        val appearance = buildMap {
            for (bot in bots) {
                val chat = bot.canonicalSession ?: continue
                val meta = bot.meta
                val ignoresFaceCopy = meta.imageKind != "photo" && meta.shape != null
                val entry = LiveUpdateAppearance(bot.name, bot.label, botLook(bot), ignoresFaceCopy)
                chat.id?.let { putIfAbsent(it, entry) }
                chat.openId?.let { putIfAbsent(it, entry) }
            }
        }
        if (appearance != liveUpdateAppearance) {
            liveUpdateAppearance = appearance
            _liveUpdateAppearanceRevision.value++
        }
    }

    private fun saveRoster(bots: List<Bot>) {
        // Only what notifications need: no session previews kept on disk.
        val slim = bots.map { Bot(name = it.name, isDefault = it.isDefault, displayName = it.displayName, uiMeta = it.uiMeta, hasAvatar = it.hasAvatar) }
        rosterPrefs.edit().putString(KEY_ROSTER, HermesJson.encodeToString(ListSerializer(Bot.serializer()), slim)).apply()
    }

    fun start() {
        scope.launch {
            var previousUrl: String? = null
            var previousConnected: Boolean? = null
            var pictureKey: Pair<String?, String?>? = null
            var callPicture: ByteArray? = null
            // The bot's picture was fetched for this gateway and target: a reconnect doesn't fetch it again. A bot
            // with none (or missing) is looked up again, so one that gets a picture later shows it.
            var pictureSettled = false
            // Shortcut updates count against Android's rate limit in the background, which bot notifications need:
            // only a change publishes, and a refused one is tried again at the next.
            var callShortcut: Pair<String?, ByteArray?>? = null
            suspend fun show(url: String?, target: CallTarget?, pictureKnown: Boolean) = withContext(Dispatchers.IO) {
                if (callShortcut?.let { it.first == url && it.second === callPicture } != true) {
                    callShortcut = if (BotShortcuts.publishCall(context, callPicture)) url to callPicture else null
                }
                wear.publishCallDisplay(url, target, callPicture, pictureKnown)
            }
            // Connected or not is all that counts here: every other state change would publish again for nothing.
            combine(settings.settings.filterNotNull(), gateways.list, connection.state.map { it is ConnectionState.Connected }) { prefs, gateways, connected ->
                Triple(gateways.current?.url, prefs.callTargets[gateways.current?.url], connected)
            }.distinctUntilChanged().collectLatest { (url, target, connected) ->
                // Switched while the old gateway's socket still stands: its roster isn't this gateway's.
                val switching = previousUrl != null && url != previousUrl && connected == previousConnected
                previousUrl = url
                previousConnected = connected
                val key = url to target?.profile
                if (key != pictureKey) { pictureKey = key; callPicture = null; pictureSettled = false }
                show(url, target, pictureKnown = callPicture != null || target?.profile == null)
                if (switching || !connected || target?.profile == null || pictureSettled) return@collectLatest
                var pictureKnown = callPicture != null
                callPicture = try {
                    val bot = api.roster().bots.firstOrNull { it.name == target.profile }
                    if (bot?.hasAvatar == true) {
                        api.avatar(bot.name)?.also { pictureKnown = true; pictureSettled = true } ?: callPicture
                    } else {
                        pictureKnown = true
                        null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { callPicture }
                show(url, target, pictureKnown)
            }
        }

        // A new socket: take stock without notifying, and ask the gateway to watch every bot's chats.
        scope.launch {
            connection.state.map { it is ConnectionState.Connected }.distinctUntilChanged().collectLatest { connected ->
                if (connected) runCatching { check(notify = false, watch = true) }
            }
        }
        scope.launch {
            // In sight, only with notifications for other chats on; the open chat is skipped below either way.
            fun notifies() = !visibility.visible.value || settings.settings.value?.notifyOtherChatsInApp == true
            // Each check reads the whole roster, and a working agent reports a change every 2 s.
            connection.events.filter { it.type == "sessions.changed" }
                .paced(DEBOUNCE_MS) {
                    if (notifies()) return@paced delay(CHECK_EVERY_MS)
                    // Nothing to tell: taking stock can wait longer, but not past the user leaving Herald or the open
                    // chat, or a reply read there would count as new later.
                    val open = host.session.value
                    withTimeoutOrNull(QUIET_CHECK_EVERY_MS) {
                        combine(visibility.visible, host.session) { inSight, chat -> !inSight || chat !== open }.first { it }
                    }
                }
                .collect { runCatching { check(notify = notifies(), watch = false) } }
        }
        // Leaving the app: a bot removed, renamed or hidden in it leaves the share sheet and launcher now,
        // not at the next connection. Only the shortcuts: marking the chats seen here would swallow a reply
        // that came in just before, whose sessions.changed check is still waiting out its debounce.
        scope.launch {
            visibility.visible.drop(1).filter { !it }.collect {
                if (connection.state.value is ConnectionState.Connected) runCatching { check(notify = false, watch = false, track = false) }
            }
        }
    }

    /** The bots the shortcuts were last published for, by name, label and look: a change publishes them again. */
    private var published: List<Bot>? = null

    /**
     * The launcher entry (the app icon's alias) the shortcuts went out under. Android drops them when the user
     * picks another app icon, which turns that entry off.
     */
    private var publishedUnder: String? = null

    private fun launcherEntry(): String? =
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.component?.className

    /** After an app icon change (Herald restarts from the new icon), puts the bot shortcuts back under it. */
    fun republishIfIconChanged() {
        if (publishedUnder == null || launcherEntry() == publishedUnder) return
        scope.launch {
            if (connection.state.value is ConnectionState.Connected) runCatching { check(notify = false, watch = false, track = false) }
        }
    }

    /** Reads the roster: keeps the shortcuts to it, and with [track] notes (and with [notify] tells) what each bot's chat did. */
    private suspend fun check(notify: Boolean, watch: Boolean, track: Boolean = true) = lock.withLock {
        val connected = connection.state.value as? ConnectionState.Connected ?: return@withLock
        val bots = try {
            api.roster().bots.forRoster()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock
        }
        if (connection.state.value !== connected) return@withLock
        if (pictureGateway != connected.gateway) {
            pictureGateway = connected.gateway
            published = null
            if (pictures.isNotEmpty()) {
                pictures.clear()
                _liveUpdateAppearanceRevision.value++
            }
        }
        updateRoster(bots)
        if (watch) {
            saveRoster(bots)
            bots.forEach { bot -> scope.launch { runCatching { api.watch(bot.name) } } }
        }
        // Shortcuts follow the roster: published on each connection, and again whenever a bot comes, goes,
        // is renamed or hidden, so the share sheet never offers one that's gone.
        val shown = bots.filterNot { it.meta.hidden }
        val look = shown.map { Bot(name = it.name, isDefault = it.isDefault, displayName = it.displayName, uiMeta = it.uiMeta, hasAvatar = it.hasAvatar) }
        val launcher = launcherEntry()
        if (watch || look != published || launcher != publishedUnder) {
            val changed = pictures.loadPictures(shown, reconnect = watch) { name ->
                if (connection.state.value === connected) api.avatar(name) else null
            }
            if (connection.state.value !== connected) return@withLock
            if (changed) _liveUpdateAppearanceRevision.value++
            withContext(Dispatchers.IO) { BotShortcuts.publish(context, shown, pictures) }
            published = look
            publishedUnder = launcher
        }
        if (!track) return@withLock
        val prefs = settings.settings.value ?: AppSettings()
        val open = host.session.value?.state?.value?.storedSessionId
        for (bot in bots) {
            val chat = bot.canonicalSession ?: continue
            // last_active lags behind new messages on the gateway; the count and newest line don't.
            val now = "${chat.openId}|${chat.messageCount}|${chat.preview}|${chat.activityAt}"
            val before = seen.put(bot.name, now)
            if (!notify || before == null || before == now) continue
            if (bot.meta.hidden || !prefs.notifyReplies) continue
            // The open chat's reply is ChatNotifier's to tell.
            if (open != null && (open == chat.id || open == chat.openId)) continue
            val storedId = chat.openId ?: continue
            val text = botsLastWords(bot, storedId) ?: continue
            notifications.postBotMessage(bot, pictures[bot.name], storedId, text)
        }
    }

    /** The newest message of the chat when it is the bot's own reply (not the user's, not machinery). */
    private suspend fun botsLastWords(bot: Bot, storedId: String): String? {
        val url = gateways.current()?.gatewayUrl ?: return null
        val page = sessions.messages(url, storedId, limit = LAST_ROWS, profile = bot.name) as? ApiResult.Success ?: return null
        val last = page.value.messages.lastOrNull { it.role == "user" || it.role == "assistant" } ?: return null
        return last.readableReplyText()
    }

    private data class LiveUpdateAppearance(val botName: String, val label: String, val look: BotLook, val ignoresFaceCopy: Boolean)

    private companion object {
        const val DEBOUNCE_MS = 1_500L

        /** How often a run of changes checks the roster while a bot's message would notify. */
        const val CHECK_EVERY_MS = 5_000L

        /** The same while none would: in sight, with notifications for other chats off. */
        const val QUIET_CHECK_EVERY_MS = 10_000L
        const val LAST_ROWS = 4
        const val KEY_ROSTER = "roster"
    }
}

internal suspend fun MutableMap<String, ByteArray>.loadPictures(
    bots: List<Bot>,
    reconnect: Boolean,
    avatar: suspend (String) -> ByteArray?,
): Boolean {
    // The roster has no avatar revision. Refresh on reconnect without discarding a photo on a failed read.
    val names = bots.filter { it.hasAvatar }.map { it.name }
    var changed = keys.retainAll(names.toSet())
    for (name in names) {
        if (!reconnect && name in this) continue
        val picture = try {
            avatar(name)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (picture != null && !picture.contentEquals(this[name])) {
            this[name] = picture
            changed = true
        }
    }
    return changed
}
