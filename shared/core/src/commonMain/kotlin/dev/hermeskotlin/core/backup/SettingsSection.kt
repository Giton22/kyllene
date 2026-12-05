package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.DeviceLocal
import dev.hermeskotlin.core.settings.PhoneOnly
import dev.hermeskotlin.core.settings.SettingsStore
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

/**
 * The app's settings in a backup: [AppSettings] as its serializer writes it, minus the [DeviceLocal] fields, so a
 * new setting is backed up and restored with no change here. What a restore may turn on is decided by [checks].
 * The settings kept per gateway are written by the gateway's address without any `user:password@`, and a restore
 * puts them back under the address as it's saved in [gateways].
 */
class SettingsSection(
    private val store: SettingsStore,
    private val checks: BackupDeviceChecks,
    private val gateways: GatewayRepository,
) : UndoableSection {

    override val id: String = ID

    override suspend fun export(): JsonElement = JsonObject(
        encodeSettings(current()).filterKeys { it !in DEVICE_LOCAL }.mapValues { (key, value) ->
            if (key in BY_GATEWAY && value is JsonObject) value.rekeyed(::withoutUserInfo) else value
        },
    )

    override suspend fun preview(backup: JsonElement, from: BackupHeader): SectionPreview {
        val plan = planSettingsRestore(current(), backup, device(from))
        return SectionPreview(changes = plan.changed, unknownKeys = plan.unknownKeys)
    }

    override suspend fun restore(backup: JsonElement, from: BackupHeader): SectionResult {
        val device = device(from)
        var plan = planSettingsRestore(current(), backup, device)
        // Planned again against the settings as they are when they're swapped, so a change made meanwhile isn't lost.
        store.update { now -> planSettingsRestore(now, backup, device).also { plan = it }.settings }
        val restored = plan.settings
        return SectionResult(
            applied = plan.changed,
            skipped = plan.skipped.map { (key, reason) -> SkippedItem(ID, key, reason) },
            turnBackOn = plan.turnBackOn,
            unknownKeys = plan.unknownKeys,
            notificationPermissionWanted = (restored.notifyReplies || restored.notifyRequests || restored.phoneRings) &&
                !checks.notificationsAllowed(),
        )
    }

    /** Every field as it is now, the [DeviceLocal] ones too: the snapshot stays on this device. */
    override suspend fun snapshot(backup: JsonElement): JsonElement {
        backup.jsonObject
        return encodeSettings(current())
    }

    override suspend fun revert(snapshot: JsonElement) {
        val before = encodeSettings(HermesJson.decodeFromJsonElement(AppSettings.serializer(), snapshot))
        current()
        store.update { now ->
            val current = encodeSettings(now)
            val base = before.filterKeys { it !in DEVICE_LOCAL && it !in NEVER_TURNED_ON }
            val keep = buildMap<String, JsonElement> {
                for ((key, value) in current) {
                    if (key in DEVICE_LOCAL || key in NEVER_TURNED_ON) put(key, value)
                }
                // Undo never weakens App lock: turning it off takes the user's own toggle in Settings.
                if (now.appLock) put(APP_LOCK, JsonPrimitive(true))
            }
            decodeSettings(JsonObject(base + keep)) ?: now
        }
    }

    private suspend fun device(from: BackupHeader) = RestoreDevice(
        hasScreenLock = checks.hasScreenLock(),
        fromPhone = from.platform == PHONE_PLATFORM,
        gateways = gateways.all().gateways.map { it.url },
    )

    /** The settings once the stored copy is read. */
    private suspend fun current(): AppSettings = store.settings.filterNotNull().first()

    companion object {
        const val ID = "settings"
    }
}

/** What restoring a backup's settings over the ones here comes to. */
internal class SettingsRestorePlan(
    val settings: AppSettings,
    /** How many settings end up different from the ones here. */
    val changed: Int,
    val skipped: List<Pair<String, SkipReason>>,
    val turnBackOn: List<TurnBackOn>,
    val unknownKeys: List<String>,
)

/** What a restore's plan needs to know of this device and of where the backup is from. */
internal class RestoreDevice(
    /** The device has a PIN, pattern or password, which App lock falls back to. */
    val hasScreenLock: Boolean = true,
    /** A phone made the backup, so its [PhoneOnly] settings are real and not a desktop's untouched defaults. */
    val fromPhone: Boolean = true,
    /** The saved gateways' addresses as they're written here, `user:password@` and all. */
    val gateways: List<String> = emptyList(),
)

/**
 * [backup]'s settings laid over [current] field by field, so one value this version can't read costs that setting
 * and not the rest: a key missing from an older backup keeps the value here, an unknown enum value takes the
 * field's default, and a key this version doesn't know is listed. [DeviceLocal] fields and [NEVER_TURNED_ON] keep
 * this device's value whatever the backup says, and so do [PhoneOnly] fields unless a phone made the backup. App lock
 * is only turned on with a screen lock, and never turned off. The settings kept per gateway ([BY_GATEWAY]) are
 * merged entry by entry: the backup's entry wins, and an entry only this device has stays.
 */
internal fun planSettingsRestore(current: AppSettings, backup: JsonElement, device: RestoreDevice = RestoreDevice()): SettingsRestorePlan {
    val theirs = backup.jsonObject
    val mine = encodeSettings(current)
    // A backup names a gateway without its `user:password@`; here it's kept as it was typed.
    val saved = device.gateways.associateBy(::withoutUserInfo)
    val overlay = LinkedHashMap<String, JsonElement>()
    val unknown = mutableListOf<String>()
    val skipped = mutableListOf<Pair<String, SkipReason>>()
    for ((written, value) in theirs) {
        val key = FIELD_NAMES[written]
        when {
            key == null -> unknown += written
            key in DEVICE_LOCAL || key in NEVER_TURNED_ON -> Unit
            key in PHONE_ONLY && !device.fromPhone -> Unit
            // Off in the backup: a restore doesn't take the lock off this device.
            key == APP_LOCK && !value.isOn() -> Unit
            key == APP_LOCK && !device.hasScreenLock -> if (!current.appLock) skipped += key to SkipReason.NoScreenLock
            key in BY_GATEWAY && value is JsonObject ->
                overlay[key] = JsonObject(mine.getValue(key).jsonObject + value.rekeyed { saved[it] ?: it })
            else -> overlay[key] = value
        }
    }
    val settings = decodeSettings(JsonObject(mine + overlay)) ?: run {
        // Something in it doesn't decode: take the keys one at a time and leave out each that breaks it.
        var kept = mine
        for ((key, value) in overlay) {
            val candidate = JsonObject(kept + (key to value))
            if (decodeSettings(candidate) != null) kept = candidate else skipped += key to SkipReason.Unreadable
        }
        decodeSettings(kept) ?: current
    }
    val restored = encodeSettings(settings)
    val turnBackOn = buildList {
        val toolsThere = (theirs[PHONE_TOOLS_ON] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        if (theirs[PHONE_TOOLS].isOn() && (!current.phoneTools || !current.phoneToolsOn.containsAll(toolsThere))) add(TurnBackOn.PhoneTools)
        if (theirs[PUSH_ANYWHERE].isOn() && !current.pushAnywhere) add(TurnBackOn.PushAnywhere)
        if (theirs[LIVE_UPDATES].isOn() && !current.liveUpdates) add(TurnBackOn.LiveUpdates)
    }
    return SettingsRestorePlan(settings, restored.count { (key, value) -> mine[key] != value }, skipped, turnBackOn, unknown)
}

private fun encodeSettings(settings: AppSettings): JsonObject = HermesJson.encodeToJsonElement(AppSettings.serializer(), settings).jsonObject

private fun decodeSettings(json: JsonObject): AppSettings? =
    runCatching { RestoreJson.decodeFromJsonElement(AppSettings.serializer(), json) }.getOrNull()

private fun JsonElement?.isOn(): Boolean = (this as? JsonPrimitive)?.booleanOrNull == true

/** [HermesJson], but a value a field can't hold (an enum constant a newer version added) reads as the field's default. */
private val RestoreJson = Json(HermesJson) { coerceInputValues = true }

/**
 * This map under its keys' gateway addresses as [address] rewrites them, without their `user:password@` first. A key
 * is an address, or one followed by `#` and a profile (`lastProjectKey`); one that isn't an address is left out.
 */
private fun JsonObject.rekeyed(address: (String) -> String): JsonObject = JsonObject(
    buildMap {
        for ((key, value) in this@rekeyed) {
            val bare = GatewayUrl.parseOrNull(key.substringBefore('#'))?.withoutUserInfo()?.value ?: continue
            put(address(bare) + key.substring(key.substringBefore('#').length), value)
        }
    },
)

private fun withoutUserInfo(address: String): String = GatewayUrl.parseOrNull(address)?.withoutUserInfo()?.value ?: address

/** [BackupHeader.platform] of a backup a phone made. */
private const val PHONE_PLATFORM = "android"

private const val APP_LOCK = "appLock"

/** The settings kept per gateway, by its address: a call's default destination and the last project. */
private val BY_GATEWAY = setOf("callTargets", "lastProjects")
private const val PHONE_TOOLS = "phoneTools"
private const val PHONE_TOOLS_ON = "phoneToolsOn"
private const val PUSH_ANYWHERE = "pushAnywhere"
private const val LIVE_UPDATES = "liveUpdates"

/**
 * Settings a restore never turns on or off: the agent's access to this phone needs its Android permissions and the
 * user's say-so here, and push needs an identity paired with the gateway from this install.
 */
private val NEVER_TURNED_ON = setOf(PHONE_TOOLS, PHONE_TOOLS_ON, PUSH_ANYWHERE, LIVE_UPDATES)

/** Each [AppSettings] field by the names a file may use for it: its own, and any older one in `@JsonNames`. */
@OptIn(ExperimentalSerializationApi::class)
private val FIELD_NAMES: Map<String, String> = AppSettings.serializer().descriptor.let { descriptor ->
    buildMap {
        for (index in 0 until descriptor.elementsCount) {
            val name = descriptor.getElementName(index)
            put(name, name)
            descriptor.getElementAnnotations(index).filterIsInstance<JsonNames>().forEach { old -> old.names.forEach { put(it, name) } }
        }
    }
}

/** The [AppSettings] fields marked [DeviceLocal]. */
private val DEVICE_LOCAL: Set<String> = fieldsMarked { it is DeviceLocal }

/** The [AppSettings] fields marked [PhoneOnly]. */
private val PHONE_ONLY: Set<String> = fieldsMarked { it is PhoneOnly }

@OptIn(ExperimentalSerializationApi::class)
private fun fieldsMarked(marked: (Annotation) -> Boolean): Set<String> = AppSettings.serializer().descriptor.let { descriptor ->
    (0 until descriptor.elementsCount)
        .filter { index -> descriptor.getElementAnnotations(index).any(marked) }
        .map { descriptor.getElementName(it) }
        .toSet()
}
