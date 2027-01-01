package dev.hermeskotlin.android.wear

import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.wear.WatchRelay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Approvals and questions in the watch's chat, as the phone's usual notifications: the watch says to answer on
 * the phone, where an approval asks for an unlock first. Posted whether or not Herald is in sight, since the
 * app never shows the watch's chat; answered through [dev.hermeskotlin.android.notify.NotificationActionReceiver].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WearRequests(private val relay: WatchRelay, private val notifications: ChatNotifications) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val posted = mutableSetOf<String>()

    /**
     * Whether a watch shows the watch's chat's requests itself (a Pebble, answering there): they're posted quietly
     * then, and only on the phone, so the watch doesn't show each twice.
     */
    var shownOnWatch: () -> Boolean = { false }

    private data class QuietRequest(
        val storedSessionId: String?,
        val title: String?,
        val request: InputRequest,
        val gatewayUrl: String?,
        val profile: String?,
    )

    /** Posted quietly over a call, by request id, with its chat's id, title and scope: the usual notification once it's over. */
    private val quiet = mutableMapOf<String, QuietRequest>()

    // Both on the main thread, so the two never interleave.
    fun start() {
        scope.launch {
            relay.session.flatMapLatest { session -> session?.state?.map { session to it } ?: flowOf(null) }.collect { pair ->
                val session = pair?.first
                val state = pair?.second
                val open = state?.inputRequests.orEmpty()
                for (request in open) {
                    if (request.id in posted) continue
                    // On a live call the voice asks it: it waits here without a sound, and off the watch, in case the
                    // call doesn't get it answered.
                    val onCall = relay.onCall
                    val gatewayUrl = session?.gateway?.value
                    val profile = session?.profile
                    if (notifications.postRequest(
                            state?.storedSessionId,
                            state?.title,
                            request,
                            quiet = onCall || shownOnWatch(),
                            gatewayUrl = gatewayUrl,
                            profile = profile,
                            profileKnown = session != null,
                        )
                    ) {
                        posted += request.id
                        if (onCall) quiet[request.id] = QuietRequest(state?.storedSessionId, state?.title, request, gatewayUrl, profile)
                    }
                }
                val ids = open.mapTo(HashSet()) { it.id }
                posted.filter { it !in ids }.forEach {
                    posted -= it
                    quiet -= it
                    notifications.cancelRequest(it)
                }
            }
        }
        scope.launch {
            relay.busy.collectLatest { busy ->
                if (busy || quiet.isEmpty()) return@collectLatest
                // An answer given just before hanging up takes a moment to come back from the gateway.
                delay(SETTLE_MS)
                // The call's over and they're still unanswered: they wait as any question does.
                val left = quiet.filterKeys { it in posted }.values.toList()
                quiet.clear()
                left.forEach { item ->
                    notifications.postRequest(
                        item.storedSessionId,
                        item.title,
                        item.request,
                        gatewayUrl = item.gatewayUrl,
                        profile = item.profile,
                        profileKnown = item.gatewayUrl != null,
                    )
                }
            }
        }
    }

    private companion object {
        const val SETTLE_MS = 3_000L
    }
}
