package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.sessions.SessionSummary

/** Another gateway's chat as the list shows it: the gateway it is on, its profile and the chat there. */
internal data class ForeignChat(val gateway: SavedGateway, val profile: String?, val session: SessionSummary) {
    /** The id the row is listed under, carrying its gateway so the same chat id on two gateways can't clash. */
    val key: String get() = foreignKey(gateway.url, session.id)
}

private const val FOREIGN_SEPARATOR = "\u001f"

/** The id a chat of [gatewayUrl] is listed under, apart from the bound gateway's rows. */
internal fun foreignKey(gatewayUrl: String, id: String): String = "gw:$gatewayUrl$FOREIGN_SEPARATOR$id"

/**
 * The rows the list shows for the other gateways' chats, each copied under its own key, and by that key the
 * gateway and the chat it stands for. A chat listed twice (a gateway listed twice by mistake) is shown once.
 */
internal fun foreignRows(lists: List<GatewayChats>): Pair<List<SessionSummary>, Map<String, ForeignChat>> {
    val byKey = LinkedHashMap<String, ForeignChat>()
    for (list in lists) for (session in list.sessions) {
        val chat = ForeignChat(list.gateway, list.profile, session)
        if (chat.key !in byKey) byKey[chat.key] = chat
    }
    val rows = byKey.values.map { chat -> chat.session.copy(id = chat.key) }
    return rows to byKey
}
