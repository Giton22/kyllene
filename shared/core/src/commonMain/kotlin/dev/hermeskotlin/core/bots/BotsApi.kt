package dev.hermeskotlin.core.bots

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.profiles.UI_META_ATTEMPTS
import dev.hermeskotlin.core.profiles.writeUiMeta
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.sessions.createTitledChat
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** The gateway calls behind Bot Mode, over the dashboard socket like Desktop's plugin makes them. */
class BotsApi(private val connection: GatewayConnection) : BotChatBackend {
    override val gateway: GatewayUrl? get() = (connection.state.value as? ConnectionState.Connected)?.gateway

    /** `profiles.list`: every profile as a bot, with its chat previews and look. Cheap: the gateway caches it per profile. */
    suspend fun roster(): BotRoster = roster(client())

    private suspend fun roster(client: JsonRpcClient): BotRoster =
        parseBotRoster(client.request("profiles.list", JsonObject(emptyMap())))

    /** A call takes its picture from the profile handling its audio on the resolved gateway. */
    suspend fun callPicture(gateway: GatewayUrl, profile: String?, profiles: ProfilesApi): ByteArray? {
        val connected = (connection.state.value as? ConnectionState.Connected)
            ?.takeIf { it.gateway == gateway } ?: return null
        val name = profile ?: profiles.launchProfile(gateway) ?: return null
        if (connection.state.value !== connected) return null
        val bots = roster(connected.client).bots
        val bot = bots.firstOrNull { it.name == name } ?: return null
        if (!bot.hasAvatar || connection.state.value !== connected) return null
        return avatar(connected.client, bot.name)?.takeIf { connection.state.value === connected && showsPicture(bot, it) }
    }

    /** The bot's picture (`profiles.get_asset`), or null when it has none and draws its shape instead. */
    suspend fun avatar(name: String): ByteArray? = avatar(client(), name)

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun avatar(client: JsonRpcClient, name: String): ByteArray? {
        val reply = client.request(
            "profiles.get_asset",
            buildJsonObject {
                put("name", name)
                put("asset", "avatar")
            },
        ) as? JsonObject ?: return null
        if ((reply["found"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val data = (reply["data"] as? JsonPrimitive)?.contentOrNull ?: return null
        return runCatching { Base64.decode(data.substringAfter("base64,")) }.getOrNull()
    }

    /**
     * Sets [name]'s picture (`profiles.set_asset`): [png] as the bot's face on every client, Desktop's included,
     * or null to take it away so its shape is drawn again. The gateway keeps one PNG, JPEG or WebP of up to 2 MB.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun setAvatar(name: String, png: ByteArray?) {
        val reply = client().request(
            "profiles.set_asset",
            buildJsonObject {
                put("name", name)
                put("asset", "avatar")
                if (png == null) put("clear", true) else put("data", "data:image/png;base64," + Base64.encode(png))
            },
            timeoutMs = SLOW_MS,
        ) as? JsonObject
        if ((reply?.get("ok") as? JsonPrimitive)?.booleanOrNull != true) throw RpcException(0, "The gateway didn't keep the picture.")
    }

    /**
     * Changes some of [name]'s Bot Mode fields (null removes one), the way Desktop writes them: the gateway
     * merges `ui_meta` per top-level key, so the whole `hermes-bots` block goes, read fresh and named by its
     * revision so a concurrent edit from Desktop isn't overwritten; a lost race reads again and retries.
     */
    suspend fun updateMeta(name: String, changes: Map<String, JsonElement?>) {
        val gateway = (connection.state.value as? ConnectionState.Connected)?.gateway
            ?: throw RpcException(0, "The gateway is disconnected.")
        updateMeta(gateway, name, BotMeta.KEY) { block ->
            JsonObject((block + changes.mapValues { it.value ?: JsonNull }).filterValues { it !is JsonNull })
        }
    }

    suspend fun dismissRoutineFailure(gateway: GatewayUrl, name: String, jobKey: String, occurrence: String) {
        updateMeta(gateway, name, ROUTINE_DISMISSALS_META_KEY) { block ->
            if (block.coversRoutineFailure(jobKey, occurrence)) block
            else JsonObject(block + (routineFailureSlot(jobKey, occurrence) to JsonPrimitive(occurrence)))
        }
    }

    private suspend fun updateMeta(
        gateway: GatewayUrl,
        name: String,
        key: String,
        update: (JsonObject) -> JsonObject,
    ) {
        repeat(UI_META_ATTEMPTS) {
            val connected = connection.state.value as? ConnectionState.Connected
            if (connected?.gateway != gateway) throw RpcException(0, "The gateway is disconnected.")
            val client = connected.client
            val bot = roster(client).bots.firstOrNull { it.name == name } ?: throw RpcException(4064, "No bot named $name.")
            val block = bot.uiMeta?.get(key) as? JsonObject ?: JsonObject(emptyMap())
            val updated = update(block)
            if (updated == block || client.writeUiMeta(name, key, updated, bot.metaRevision(key), refused = "The gateway didn't save it.")) return
        }
        throw RpcException(0, "Changed elsewhere at the same time. Try again.")
    }

    /**
     * Makes the gateway watch [profile]'s chats, so `sessions.changed` fires when the bot's chat moves:
     * it only watches profiles a call has named, and the roster call doesn't count (change_watcher.py).
     */
    suspend fun watch(profile: String) {
        client().request(
            "session.list",
            buildJsonObject {
                put("profile", profile)
                put("title", BOT_CHAT_TITLE)
                put("limit", 1)
            },
        )
    }

    override suspend fun botChat(profile: String): BotSession? =
        roster().bots.firstOrNull { it.name == profile }?.canonicalSession?.takeIf { it.openId != null }

    /**
     * Starts the profile's Bot Chat the way Desktop does: a hidden session that follows the profile's current
     * model, titled at once so the name is claimed before anything else can take it (and the row exists
     * before the first prompt). Returns its stored id.
     */
    override suspend fun startBotChat(profile: String): String = startChat(profile).second

    /**
     * Makes a new bot, Desktop's New Agent: the profile (cloning the default's configuration, sharing its
     * keys), its look and title in `ui_meta` (which makes it a Bot Mode bot), then a check that it has a
     * model it can use. Returns whether it does; without one it is made but can't answer yet.
     */
    suspend fun createBot(draft: BotDraft): BotCreated {
        val client = client()
        client.request(
            "profiles.create",
            buildJsonObject {
                put("name", draft.profile)
                listOf(draft.title, draft.description).filter { it.isNotBlank() }.joinToString(" — ").takeIf { it.isNotEmpty() }
                    ?.let { put("description", it) }
                put("clone_from", Bot.DEFAULT)
                put("share_auth", true)
                put("soul", draft.soul.ifBlank { composeSoul(displayNameFor(draft.profile, draft.title), draft.profile, draft.title, draft.description) })
            },
            timeoutMs = SLOW_MS,
        )
        updateMeta(draft.profile, draft.look() + mapOf("created" to JsonPrimitive(currentTimeMillis())))
        val check = runCatching { runtimeCheck(draft.profile) }.getOrNull()
        return BotCreated(draft.profile, readyToChat = check?.ok != false, problem = check?.error)
    }

    /**
     * Whether [profile]'s model can be served now (`setup.runtime_check`, the resolver a new session uses).
     * Never an RPC error on the gateway's side: an unknown profile or a refused key is `ok: false`.
     */
    suspend fun runtimeCheck(profile: String): RuntimeCheck {
        val reply = client().request("setup.runtime_check", buildJsonObject { put("profile", profile) }) as? JsonObject
        return RuntimeCheck(
            ok = (reply?.get("ok") as? JsonPrimitive)?.booleanOrNull != false,
            error = (reply?.get("error") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * Starts a just-made bot's Bot Chat with Desktop's intro, so the bot greets its owner once. Only for a
     * bot just made: any other open must never send it (each one is a model turn in the user's name).
     */
    suspend fun startWithIntro(profile: String): String {
        // Not the chat a titled create would hand back: another client may have opened it first, and greeted it.
        val (runtime, stored) = startChat(profile, reuse = false)
        client().request(
            "prompt.submit",
            buildJsonObject {
                put("session_id", runtime)
                put("text", KICKOFF)
            },
        )
        return stored
    }

    /**
     * Sends [text] to [profile]'s Bot Chat [storedSessionId] without opening it in the app, as a reply
     * typed into the bot's notification: the chat is attached on this socket and the prompt submitted;
     * the bot's answer shows up like any other.
     */
    suspend fun sendToBot(profile: String, storedSessionId: String, text: String) = sendToChat(profile, storedSessionId, text)

    /**
     * Sends [text] to the stored chat [storedSessionId] in [profile] (null: the gateway's launch profile) without
     * opening it in the app: attached on this socket and the prompt submitted.
     */
    suspend fun sendToChat(profile: String?, storedSessionId: String, text: String) {
        val client = client()
        val resumed = client.request(
            "session.resume",
            buildJsonObject {
                put("session_id", storedSessionId)
                profile?.let { put("profile", it) }
                put("source", CLIENT_SOURCE)
                put("cols", TERMINAL_COLUMNS)
                put("omit_messages", true)
            },
        ) as? JsonObject
        val runtime = (resumed?.get("session_id") as? JsonPrimitive)?.contentOrNull ?: throw RpcException(0, "Couldn't open the chat.")
        client.request(
            "prompt.submit",
            buildJsonObject {
                put("session_id", runtime)
                put("text", text)
            },
        )
    }

    /** What the editor shows of a bot beyond the roster: its SOUL and description (`profiles.describe`). */
    suspend fun describe(name: String): BotDetails {
        val reply = client().request("profiles.describe", buildJsonObject { put("name", name) }) as? JsonObject
        fun text(key: String) = (reply?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
        return BotDetails(soul = text("soul"), description = text("description"))
    }

    /** Saves an edit: the profile's description and SOUL when they changed, and only the look fields that did. */
    suspend fun editBot(name: String, description: String?, soul: String?, look: Map<String, JsonElement?>) {
        if (description != null || soul != null) {
            client().request(
                "profiles.configure",
                buildJsonObject {
                    put("name", name)
                    description?.let { put("description", it) }
                    soul?.let { put("soul", it) }
                },
                timeoutMs = SLOW_MS,
            )
        }
        if (look.isNotEmpty()) updateMeta(name, look)
    }

    /**
     * Saves an edit with a new picture ([png]), or with the picture taken away (null), in the order that never
     * tells a client to draw a picture that isn't there: a new one goes up before the look that says
     * `imageKind: photo`, and one taken away goes once the look no longer says so. When the gateway doesn't keep
     * the picture, the rest is still saved (without the `imageKind` that would name it) and what went wrong comes
     * back; null when all of it was kept. When the rest fails it throws, as [editBot] does, and a picture to take
     * away is left in place.
     */
    suspend fun editBotWithAvatar(name: String, description: String?, soul: String?, look: Map<String, JsonElement?>, png: ByteArray?): Exception? {
        if (png == null) {
            editBot(name, description, soul, look)
            return avatarProblem { setAvatar(name, null) }
        }
        val problem = avatarProblem { setAvatar(name, png) }
        editBot(name, description, soul, if (problem == null) look else look - "imageKind")
        return problem
    }

    private suspend fun avatarProblem(write: suspend () -> Unit): Exception? = try {
        write()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e
    }

    /**
     * Sets the model [profile] runs ([provider]'s [model]): the bot's own, which every chat following its
     * configuration picks up, its Bot Chat included. The gateway may want a pick confirmed first (a costly
     * or data-sharing model): then nothing is written and its warning comes back, to send again with
     * [confirmed] once the user agrees. Null when it was saved.
     */
    suspend fun setModel(profile: String, model: String, provider: String, confirmed: Boolean = false): String? {
        val reply = client().request(
            "profiles.configure",
            buildJsonObject {
                put("name", profile)
                put("model", model)
                put("provider", provider)
                if (confirmed) put("confirm_expensive_model", true)
            },
            timeoutMs = SLOW_MS,
        ) as? JsonObject
        if ((reply?.get("confirm_required") as? JsonPrimitive)?.booleanOrNull == true) {
            return (reply["confirm_message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Use this model?"
        }
        val saved = ((reply?.get("applied") as? JsonObject)?.get("model") as? JsonPrimitive)?.booleanOrNull
        if (saved == false) throw RpcException(0, "The gateway didn't save the model.")
        return null
    }

    /**
     * Copies [bot] as a new bot named `<name>-2` (the first free number), configuration, skills, SOUL and
     * memory included, with the same look and "(copy)" after its title. Returns the new profile.
     */
    suspend fun duplicate(bot: Bot, taken: Set<String>): String {
        val name = (2..99).map { n -> bot.name.take(64 - "-$n".length) + "-$n" }.firstOrNull { it !in taken }
            ?: throw RpcException(0, "No free name for the copy.")
        client().request(
            "profiles.create",
            buildJsonObject {
                put("name", name)
                put("clone_from", bot.name)
                bot.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
            },
            timeoutMs = SLOW_MS,
        )
        val look = bot.metaBlock.filterKeys { it != "created" && it != "chat" } +
            ("title" to JsonPrimitive("${bot.label} (copy)")) + ("created" to JsonPrimitive(currentTimeMillis()))
        updateMeta(name, look)
        return name
    }

    /** [reuse]: on the session authority, the profile's Bot Chat when it has one (see [createTitledChat]). */
    private suspend fun startChat(profile: String, reuse: Boolean = true): Pair<String, String> =
        client().createTitledChat(profile, BOT_CHAT_TITLE, taken = { BotChatTakenException() }, reuse = reuse) {
            put("hidden", true)
            put("follow_profile_config", true)
        }

    private fun client(): JsonRpcClient = (connection.state.value as? ConnectionState.Connected)?.client
        ?: throw RpcException(0, "Not connected to the gateway.")

    companion object {
        /** A Bot Chat is the profile's session with exactly this title; there is at most one. */
        const val BOT_CHAT_TITLE = "Bot Chat"

        /** Same surface hint as [dev.hermeskotlin.core.chat.ChatSession]: Markdown and pictures show here. */
        private const val CLIENT_SOURCE = "desktop"
        private const val TERMINAL_COLUMNS = 80

        /** Making or copying a profile seeds its skills and writes files; it takes a while. */
        private const val SLOW_MS = 120_000L

        /** Desktop's first line of a new bot's chat (canonical-chat.ts `kickoffText`). */
        const val KICKOFF = "Hey, tell me about yourself!"

        private fun currentTimeMillis(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()
    }
}

const val ROUTINE_DISMISSALS_META_KEY = "kyllene-routine-dismissals"

private fun routineFailureSlot(jobKey: String, occurrence: String): String =
    "$jobKey:${occurrence.substringBefore(':')}"

/** Newer dismissals cover stale copies of a problem, only within the same kind for this job. */
@OptIn(ExperimentalTime::class)
fun JsonObject.coversRoutineFailure(jobKey: String, occurrence: String): Boolean {
    val kind = occurrence.substringBefore(':')
    val at = runCatching { Instant.parse(occurrence.substringAfter(':')) }.getOrNull() ?: return false
    // Older clients can still record an acknowledgment in the original job slot.
    return sequenceOf(get(routineFailureSlot(jobKey, occurrence)), get(jobKey)).any { stored ->
        val acknowledged = (stored as? JsonPrimitive)?.contentOrNull ?: return@any false
        if (acknowledged.substringBefore(':') != kind) return@any false
        val acknowledgedAt = runCatching { Instant.parse(acknowledged.substringAfter(':')) }.getOrNull()
        acknowledgedAt != null && acknowledgedAt >= at
    }
}
