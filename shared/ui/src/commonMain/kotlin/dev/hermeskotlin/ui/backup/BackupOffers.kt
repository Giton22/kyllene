package dev.hermeskotlin.ui.backup

import dev.hermeskotlin.core.backup.GatewayBackupEntry
import dev.hermeskotlin.core.gateway.GatewayUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** A backup from another install found on [gateway] after a sign-in, to offer restoring. */
data class BackupOffer(val gateway: GatewayUrl, val entry: GatewayBackupEntry)

/**
 * The offer to restore a backup found on a gateway, made once after a sign-in to it and never on a reconnect.
 * [find] asks the gateway (one listing; null when there's nothing to offer or the user answered before) and
 * [remember] keeps the answer, so it isn't asked again.
 */
class BackupOffers(
    private val scope: CoroutineScope,
    private val find: suspend (GatewayUrl) -> GatewayBackupEntry?,
    private val remember: suspend (GatewayUrl) -> Unit,
) {
    private val _offer = MutableStateFlow<BackupOffer?>(null)
    val offer: StateFlow<BackupOffer?> = _offer.asStateFlow()

    /** The gateway in use. */
    private var current: GatewayUrl? = null
    private var looking: Job? = null

    /** The user just signed in to [gateway]: looks for a backup to offer there. */
    fun signedIn(gateway: GatewayUrl) {
        current = gateway
        _offer.value = null
        looking?.cancel()
        looking = scope.launch {
            val entry = try {
                find(gateway)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A gateway that can't be asked has nothing to offer.
                null
            } ?: return@launch
            // An answer for a gateway the user has left since isn't shown on another's chats.
            if (current == gateway) _offer.value = BackupOffer(gateway, entry)
        }
    }

    /** The gateway in use is [gateway] now (null: none, signed out). An offer for another one goes. */
    fun gatewayChanged(gateway: GatewayUrl?) {
        if (gateway == current) return
        current = gateway
        looking?.cancel()
        _offer.value = null
    }

    /** Restore or Not now: either way the offer goes and isn't made for its gateway again. The offer answered, if any. */
    fun answer(): BackupOffer? {
        val answered = _offer.value ?: return null
        _offer.value = null
        scope.launch { remember(answered.gateway) }
        return answered
    }
}
