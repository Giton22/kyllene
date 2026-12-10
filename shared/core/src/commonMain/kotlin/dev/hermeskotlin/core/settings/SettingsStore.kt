package dev.hermeskotlin.core.settings

import dev.hermeskotlin.wearlink.WakeEndSilence

import dev.hermeskotlin.core.bots.SidebarMode
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialInfo
import kotlinx.serialization.Serializable

enum class ThemeMode { System, Light, Dark }

/** The accent [AppSettings.accent] starts with: Desktop's blue. */
const val DEFAULT_ACCENT = "Blue"

/** How much bigger or smaller than the system font size the app draws text. */
enum class TextSize(val scale: Float) {
    Small(0.9f),
    Default(1f),
    Large(1.15f),
    Largest(1.3f),
}

/** How much of the chat background shows through: [veil] is how opaque the app's background color lies over it. */
enum class WallpaperStrength(val veil: Float) {
    Faint(0.88f),
    Medium(0.75f),
    Strong(0.55f),
}

/**
 * How long a voice chat waits after you stop talking before it sends. Desktop's chat uses 1.25 s
 * and the terminal 3 s; on a phone people pause mid-thought, so the default sits between.
 */
enum class VoicePause(val millis: Long) {
    Short(1_250),
    Normal(2_000),
    Long(3_000),
}

/**
 * Who writes down dictation: the phone's own speech recognizer ([Device]: words appear as you talk, and
 * nothing is sent anywhere until you send the message), or the profile's speech-to-text on the gateway
 * ([Gateway]: the recording is uploaded once you stop). Device falls back to the gateway on a phone
 * without a recognizer.
 */
enum class DictationEngine { Device, Gateway }

/**
 * What a message sent while a reply is running does: [Steer] slips it into the running turn (the model
 * reads it after its current tool call), [Queue] holds it for the next turn, [StopAndSend] stops the
 * reply and sends it as a fresh turn.
 */
enum class RunningSend { Steer, Queue, StopAndSend }

/**
 * A setting that belongs to this device only, such as the desktop's zoom: a backup leaves it out, and a restore keeps
 * the value here. Without it, a phone's backup would reset the laptop's, since defaults are written too.
 */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
annotation class DeviceLocal

/**
 * A setting that only means something on a phone, such as the Pebble's prompts: a backup carries it, and a restore
 * takes it only from a backup a phone made. Without it, a desktop's backup would reset the phone's, since defaults are
 * written too.
 */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
annotation class PhoneOnly

/**
 * App-side preferences, kept on the device (not on the gateway). New fields need defaults. A renamed field keeps its
 * old name with `@JsonNames`. A field that belongs to this device only gets [DeviceLocal]. A field that only a phone
 * shows or uses gets [PhoneOnly].
 */
@Serializable
data class AppSettings(
    val theme: ThemeMode = ThemeMode.System,
    /** Dark mode uses true black backgrounds (OLED). */
    val pureBlack: Boolean = false,
    /**
     * The accent preset's name (the design system's `AccentPalette`). A string, not an enum, so a preset that a
     * newer version added reads as the default here instead of making the whole stored settings unreadable.
     */
    val accent: String = DEFAULT_ACCENT,
    /**
     * The colored glows: behind the top of each screen; under prompts, the app mark, Send, New chat, the main
     * buttons and live subagent cards; on the voice screen; and the assistant edge's halo. Off, all flat.
     */
    val glow: Boolean = true,
    val textSize: TextSize = TextSize.Default,
    val opaqueComposer: Boolean = false,
    /**
     * The language picked in Settings › Language, as a BCP 47 tag (`de`, `pt-BR`); null follows the system. Kept here
     * on the desktop and on Android 12 and older; Android 13 and later keep the app's language themselves, so there
     * this stays unused. A tag for a language the app no longer ships reads as null.
     */
    @DeviceLocal
    val language: String? = null,
    /** How strongly the chat background (kept by [WallpaperStore]) shows, when there is one. */
    val wallpaperStrength: WallpaperStrength = WallpaperStrength.Faint,
    val showReasoning: Boolean = true,
    val showToolActivity: Boolean = true,
    /** Tokens each reply took, under it. */
    val showUsage: Boolean = true,
    /** The time under each prompt and finished reply. */
    val showTimestamps: Boolean = true,
    /** Long lines in code blocks wrap; off, a block scrolls sideways. */
    val wrapCode: Boolean = false,
    /** Show the profile's pet (when the gateway has one on) above the composer. */
    val showPet: Boolean = true,
    /** Automatically fetch linked webpages and thumbnails; off until the user opts in. */
    val showLinkPreviews: Boolean = false,
    /** Android: web links open in the browser app instead of a Custom Tab over the app. Mail and APK links are unaffected. */
    @PhoneOnly
    val openWebLinksInBrowser: Boolean = false,
    /** The gateway's Next Prompt plugin's suggested next message, over the composer once a turn ends. */
    val suggestedReplies: Boolean = true,
    val voicePause: VoicePause = VoicePause.Normal,
    /** Default call destination per saved gateway; absence starts a new conversation in its selected profile. */
    val callTargets: Map<String, CallTarget> = emptyMap(),
    /** The mic for dictation in the composer and on an empty chat. Off, it goes, and the model name gets the room. */
    val dictation: Boolean = true,
    @PhoneOnly
    val dictationEngine: DictationEngine = DictationEngine.Device,
    /**
     * The phone's and the watch's wake phrase, each off until turned on. Heard in the device's one short window
     * while the app is on screen, a phrase starts that device's voice: a live call where the profile has one, or one
     * request; it's never the request itself. A switch stays with the phone it was turned on at: a restore never
     * starts a device listening.
     */
    @DeviceLocal
    val phoneWake: Boolean = false,
    /**
     * The phone's wake phrase also listens in its short window when the screen turns on while the app is out of sight,
     * using an on-device recognizer and a microphone foreground service armed while the app was visible. Defaults off;
     * toggling it never turns [phoneWake] on. Local to this phone.
     */
    @DeviceLocal
    val phoneWakeBackground: Boolean = false,
    /**
     * With [phoneWakeBackground]'s standby on: out of sight the phone also listens with the screen off or locked, in
     * windows of up to 30 s with a longer pause between (`PHONE_SUSTAINED_WINDOW_MS`, `PHONE_SUSTAINED_GAP_MS` in
     * wearlink), not only as the screen turns on. Defaults off; local to this phone.
     */
    @DeviceLocal
    val phoneWakeAlways: Boolean = false,
    /** As [phoneWakeAlways], only while the phone is charging; unplugged, the standby goes back to its screen-on window. */
    @DeviceLocal
    val phoneWakeCharging: Boolean = false,
    @DeviceLocal
    val watchWake: Boolean = false,
    /** The phrases, space-separated, as saved ([WakePhrases.normalize]); empty is none, and neither device listens. Both devices. */
    @PhoneOnly
    val wakePhrases: String = "",
    /** A quiet spell this long ends a request a wake phrase started (0.5–10 s); a voice chat started by hand keeps its own pause. */
    @PhoneOnly
    val wakeEndSilenceMs: Int = WakeEndSilence.DEFAULT_MS,
    /** What tapping Send does while a reply is running; a long press on Send picks another for one message. */
    val runningSend: RunningSend = RunningSend.Steer,
    /**
     * What every new chat started here tells the agent first, out of sight (`putStartInstruction`), such as "I'm on
     * my phone: keep replies short". Blank: nothing. Chats already going keep what they started with.
     */
    val startInstruction: String = "",
    /** A new chat starts in the project the last one was started in, on its gateway and profile (see [lastProjects]). */
    val useLastProject: Boolean = true,
    /**
     * The folder of the project the last new chat was started in or moved to, by [lastProjectKey]. No entry: the
     * last one had no project.
     */
    val lastProjects: Map<String, String> = emptyMap(),
    /** Notify when a turn finishes while the app is in the background. */
    val notifyReplies: Boolean = true,
    /** Notify when the agent waits on an approval or a question while the app is in the background. */
    val notifyRequests: Boolean = true,
    /**
     * Replies and requests in chats other than the one on screen notify while Herald is open too, as they do
     * in the background.
     */
    val notifyOtherChatsInApp: Boolean = false,
    /**
     * While in a chat, Herald tells of the other chats: a dot on Sessions, the banner, Next and the buzz. Off by
     * default; off, nothing watches them and the gateway's live list isn't polled for them.
     */
    val otherChatsAlerts: Boolean = false,
    /** With [otherChatsAlerts], a strip over the chat when another chat replies or starts waiting on the user. */
    val otherChatsBanner: Boolean = true,
    /** With [otherChatsAlerts], a short buzz when another chat starts waiting on the user (not for replies). */
    @PhoneOnly
    val otherChatsVibrate: Boolean = true,
    /**
     * Bot messages reach the phone off the gateway's network too, end-to-end encrypted through ntfy (herald-push).
     * The one thing that keeps Herald up in the background, with a quiet notification.
     */
    val pushAnywhere: Boolean = false,
    val liveUpdates: Boolean = false,
    /** The agent may use tools on this phone ([phoneToolsOn]); off, none of them, whatever their own switches say. */
    val phoneTools: Boolean = false,
    /** The phone tools switched on, by gateway name (`PhoneTool.id`). Each starts off. */
    val phoneToolsOn: List<String> = emptyList(),
    /** Per-tool write/action confirmation preferences, keyed by `PhoneTool.id`; does not enable a tool or grant Android access. */
    @PhoneOnly
    val phoneToolsAsk: Map<String, Boolean> = emptyMap(),
    /**
     * An approval or a question from a chat out of sight rings like an incoming call instead of a plain notification.
     * Only with [phoneTools] on (see [ringsForAnswers]). It only ever rings this phone: the agent never calls anyone.
     */
    @PhoneOnly
    val phoneRings: Boolean = false,
    /** Answering such a call puts Hermes on the line to ask it aloud, with no chat on screen; off, Answer opens the chat. */
    @PhoneOnly
    val phoneRingsTalk: Boolean = true,
    /**
     * Such a call rings Herald on the watch too, where answering puts Hermes on the line in a live call. Only when the
     * gateway talks live, since the watch has no chat to open instead.
     */
    @PhoneOnly
    val watchRings: Boolean = true,
    /**
     * Herald talks to its Pebble watchapp. Off, the watchapp is told so and nothing goes to it: no turns, no rings,
     * no requests.
     */
    @PhoneOnly
    val pebble: Boolean = true,
    /**
     * Approvals and questions can be answered on a Pebble, as they come or when it rings. Off by default: a watch's
     * answer doesn't ask for the phone's unlock. Off, the Pebble says to answer on the phone.
     */
    @PhoneOnly
    val pebbleAnswers: Boolean = false,
    /** What the Pebble's hold-Select menu offers to ask with a press, in order (Settings → Connected devices). */
    @PhoneOnly
    val pebblePrompts: List<String> = DEFAULT_PEBBLE_PROMPTS,
    /**
     * Nothing rings from [quietFrom] to [quietUntil], minutes into the day on this phone's clock: the agent's calls
     * don't get through, and an approval or a question is the usual notification (see `quietNow`).
     */
    @PhoneOnly
    val quietHours: Boolean = false,
    @PhoneOnly
    val quietFrom: Int = 22 * 60,
    @PhoneOnly
    val quietUntil: Int = 7 * 60,
    /** Ask GitHub, where the app is published, whether a newer release is out. */
    val checkForUpdates: Boolean = true,
    /** Ask for a fingerprint, face or the screen lock when Herald opens, and keep it out of Recents. */
    val appLock: Boolean = false,
    /** Models starred in the model picker (`provider/id`, see `ModelOption.starKey`), first starred first. */
    val starredModels: List<String> = emptyList(),
    /** Models last picked in the model picker (`provider/id`), newest first. */
    val recentModels: List<String> = emptyList(),
    /** The sidebar's Pinned section is folded: only pinned chats that are open or have something going on show. */
    val pinnedCollapsed: Boolean = false,
    /** The sidebar's Threads section is folded the same way: only threads that are open or have something going on show. */
    val threadsCollapsed: Boolean = false,
    /** The sidebar shows its projects as one button that opens a list, not a row of chips that scrolls sideways. */
    @DeviceLocal
    val projectsAsDropdown: Boolean = false,
    /** The Chats / Bots switch at the top of the sidebar. Off, the sidebar always shows [sidebarView]. */
    val sidebarModeSwitch: Boolean = true,
    /** What the sidebar shows while [sidebarModeSwitch] is off; with the switch, the side last picked on each gateway shows. */
    val sidebarView: SidebarMode = SidebarMode.Chats,
    /** The sidebar's pages (Inbox, Scheduled, Archived and the rest) as buttons above the chats. Off, none of them. */
    val sidebarNav: Boolean = true,
    /**
     * The sidebar pages left out of [sidebarNav], by name (`SidebarPage.name`). What's hidden is kept, not what's shown,
     * so a page a newer version adds shows until it's turned off. Kept while [sidebarNav] is off, for when it's back on.
     */
    val sidebarNavHidden: List<String> = emptyList(),
    /** Desktop: closing the window keeps Herald in the tray, still telling of replies and questions. */
    @DeviceLocal
    val closeToTray: Boolean = false,
    /** Desktop: Ctrl+Shift+Space from any app opens a small composer that sends to the open chat. */
    @DeviceLocal
    val quickEntry: Boolean = true,
    /** Desktop: how big everything is drawn, in percent (Ctrl+= and Ctrl+-). */
    @DeviceLocal
    val zoom: Int = 100,
    /** Desktop: the sidebar's width in dp, as its edge was last dragged to. */
    @DeviceLocal
    val sidebarWidth: Int = 304,
    @DeviceLocal
    val detailRailWidth: Int? = null,
)

/** The Pebble's prompts until they're edited. */
val DEFAULT_PEBBLE_PROMPTS = listOf("Summarize my day", "What's running?", "What needs my attention?")

/** Approvals and questions are answered on a Pebble: its switch is on, and so is answering there. */
val AppSettings.answersOnPebble: Boolean get() = pebble && pebbleAnswers

/** Where [AppSettings.lastProjects] keeps [gateway]'s project for [profile] (null: the launch profile). */
fun lastProjectKey(gateway: GatewayUrl, profile: String?): String = gateway.value + (profile?.let { "#$it" } ?: "")

/** The folder a new chat on [gateway] and [profile] starts in: the last one's project, while [AppSettings.useLastProject] is on. */
fun AppSettings.startProject(gateway: GatewayUrl, profile: String?): String? =
    if (useLastProject) lastProjects[lastProjectKey(gateway, profile)] else null

/** [folder] (null: no project) is the project the last new chat on [gateway] and [profile] was started in. */
fun AppSettings.withLastProject(gateway: GatewayUrl, profile: String?, folder: String?): AppSettings {
    val key = lastProjectKey(gateway, profile)
    return copy(lastProjects = if (folder == null) lastProjects - key else lastProjects + (key to folder))
}

/** What the sidebar shows when [picked] is the side last picked with its switch: [AppSettings.sidebarView] while the switch is off. */
fun AppSettings.sidebarMode(picked: SidebarMode): SidebarMode = if (sidebarModeSwitch) picked else sidebarView

/** Whether the sidebar has the button for its page [name] (`SidebarPage.name`): the section is on and the page isn't hidden. */
fun AppSettings.showsSidebarPage(name: String): Boolean = sidebarNav && name !in sidebarNavHidden

/** [name]'s button (`SidebarPage.name`) shown or hidden in the sidebar's pages. */
fun AppSettings.withSidebarPage(name: String, shown: Boolean): AppSettings =
    copy(sidebarNavHidden = if (shown) sidebarNavHidden - name else (sidebarNavHidden + name).distinct())

/** The [AppSettings.startInstruction] a new chat starts with, trimmed; null when there is none or the settings aren't read yet. */
fun SettingsStore.startInstruction(): String? = settings.value?.startInstruction?.trim()?.takeIf { it.isNotEmpty() }

/**
 * Holds [AppSettings]: null until the stored copy is read, so the first frame can wait for the
 * right theme instead of flashing the wrong one. Changes apply at once and are saved behind.
 */
class SettingsStore(private val store: KeyValueStore, private val scope: CoroutineScope) {

    private val _settings = MutableStateFlow<AppSettings?>(null)
    val settings: StateFlow<AppSettings?> = _settings.asStateFlow()

    private val writes = Mutex()

    init {
        scope.launch {
            val stored = store.get(KEY)?.let { runCatching { HermesJson.decodeFromString(AppSettings.serializer(), it) }.getOrNull() }
            // An update made before the read finished wins over the stored copy.
            _settings.compareAndSet(null, stored ?: AppSettings())
        }
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = _settings.updateAndGet { transform(it ?: AppSettings()) } ?: return
        scope.launch {
            writes.withLock {
                // Only the newest value matters if several writes queue up.
                if (_settings.value == next) store.put(KEY, HermesJson.encodeToString(AppSettings.serializer(), next))
            }
        }
    }

    private companion object {
        const val KEY = "settings.v1"
    }
}
