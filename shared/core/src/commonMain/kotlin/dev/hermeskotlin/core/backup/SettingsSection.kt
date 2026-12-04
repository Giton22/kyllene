package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.DeviceLocal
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
 */
class SettingsSection(private val store: SettingsStore, private val checks: BackupDeviceChecks) : UndoableSection {

    override val id: String = ID

    override suspend fun export(): JsonElement = JsonObject(encodeSettings(current()).filterKeys { it !in DEVICE_LOCAL })

    override suspend fun preview(backup: JsonElement): SectionPreview {
        val plan = planSettingsRestore(current(), backup, checks.hasScreenLock())
        return SectionPreview(changes = plan.changed, unknownKeys = plan.unknownKeys)
    }

    override suspend fun restore(backup: JsonElement): SectionResult {
        val hasScreenLock = checks.hasScreenLock()
        var plan = planSettingsRestore(current(), backup, hasScreenLock)
        // Planned again against the settings as they are when they're swapped, so a change made meanwhile isn't lost.
        store.update { now -> planSettingsRestore(now, backup, hasScreenLock).also { plan = it }.settings }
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
    override suspend fun snapshot(backup: JsonElement): JsonElement = encodeSettings(current())

    override suspend fun revert(snapshot: JsonElement) {
        val before = HermesJson.decodeFromJsonElement(AppSettings.serializer(), snapshot)
        current()
        store.update { before }
    }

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

/**
 * [backup]'s settings laid over [current] field by field, so one value this version can't read costs that setting
 * and not the rest: a key missing from an older backup keeps the value here, an unknown enum value takes the
 * field's default, and a key this version doesn't know is listed. [DeviceLocal] fields and [NEVER_TURNED_ON] keep
 * this device's value whatever the backup says, and App lock is only turned on with a screen lock.
 */
internal fun planSettingsRestore(current: AppSettings, backup: JsonElement, hasScreenLock: Boolean): SettingsRestorePlan {
    val theirs = backup.jsonObject
    val mine = encodeSettings(current)
    val overlay = LinkedHashMap<String, JsonElement>()
    val unknown = mutableListOf<String>()
    val skipped = mutableListOf<Pair<String, SkipReason>>()
    for ((written, value) in theirs) {
        val key = FIELD_NAMES[written]
        when {
            key == null -> unknown += written
            key in DEVICE_LOCAL || key in NEVER_TURNED_ON -> Unit
            key == APP_LOCK && value.isOn() && !hasScreenLock -> if (!current.appLock) skipped += key to SkipReason.NoScreenLock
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

private const val APP_LOCK = "appLock"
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
@OptIn(ExperimentalSerializationApi::class)
private val DEVICE_LOCAL: Set<String> = AppSettings.serializer().descriptor.let { descriptor ->
    (0 until descriptor.elementsCount)
        .filter { index -> descriptor.getElementAnnotations(index).any { it is DeviceLocal } }
        .map { descriptor.getElementName(it) }
        .toSet()
}
