package dev.hermeskotlin.core.push

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.Serializable

/**
 * The plaintext inside a push envelope (docs/push-protocol.md). One shape for every type; the fields a type
 * doesn't use stay null.
 */
@Serializable
data class PushMessage(
    val id: String,
    val ts: Long,
    val type: String,
    val bot: String? = null,
    val label: String? = null,
    val session: String? = null,
    val text: String? = null,
    @SerialName("request_id") val requestId: String? = null,
    val command: String? = null,
    val description: String? = null,
    val choices: List<String> = emptyList(),
    val expires: Long? = null,
    val choice: String? = null,
    /** A [PHONE_CALL]'s reason and, maybe, its details. */
    val reason: String? = null,
    val details: String? = null,
    val profile: String? = null,
    /** A [CRON_RUN]'s job id, its run (the output file's name, `YYYY-MM-DD_HH-MM-SS`), and how it went. */
    val job: String? = null,
    val run: String? = null,
    val status: String? = null,
    /** A [CRON_RUN] the user wants a notification for; otherwise it only goes into the Inbox. */
    val notify: Boolean = false,
    /** When a [CRON_RUN] finished, unix seconds. */
    val at: Long? = null,
    /** The final persisted assistant row in [session], when the watcher supplies it. */
    @SerialName("reply_row_id") @Serializable(with = ReplyRowId::class) val replyRowId: Long? = null,
) {
    companion object {
        // The types the phone acts on. The others in docs/push-protocol.md (approval, and the
        // phone → gateway ones) arrive with the code that handles them.
        const val BOT_MESSAGE = "bot_message"
        const val PING = "ping"

        /** A phone tool call waits on the gateway ([requestId]); the phone fetches it over the socket. */
        const val PHONE_REQUEST = "phone_request"

        /**
         * The agent calls the user (`phone_call_me`, request [requestId], until [expires]): the call itself, so the
         * phone rings even when it can't reach the gateway. The answer goes back over the socket.
         */
        const val PHONE_CALL = "phone_call"

        /** A cron job the user follows finished a run ([job], [run], [status], [text] its start). */
        const val CRON_RUN = "cron_run"

        /** Gateway → phone messages are news; older than a day they're dropped. */
        const val MAX_AGE_G2P_SECONDS = 24 * 3600L

        /** Clocks differ; further ahead than this is a forgery or a broken clock. */
        const val MAX_SKEW_SECONDS = 300L
    }
}

// Missing means legacy. A present field must be a positive JSON integer, never a coerced string or null.
private object ReplyRowId : KSerializer<Long?> {
    private val delegate = Long.serializer().nullable
    override val descriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: Long?) = delegate.serialize(encoder, value)
    override fun deserialize(decoder: Decoder): Long {
        val number = (decoder as JsonDecoder).decodeJsonElement() as? JsonPrimitive
        return number?.takeUnless { it.isString }?.content?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw SerializationException("Invalid reply row")
    }
}

/** What the phone sends the gateway once, over the trusted connection, to receive pushes. */
@Serializable
data class PushRegistration(
    @SerialName("device_id") val deviceId: String,
    val name: String,
    val server: String,
    @SerialName("push_topic") val pushTopic: String,
    @SerialName("reply_topic") val replyTopic: String,
    @SerialName("enc_pub") val encPub: String,
    @SerialName("sig_pub") val sigPub: String,
)

/** The gateway's answer: the keys the phone pins. */
@Serializable
data class PushGateway(
    @SerialName("gateway_id") val gatewayId: String,
    @SerialName("enc_pub") val encPub: String,
    @SerialName("sig_pub") val sigPub: String,
    val version: Int = 1,
)
