package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.profiles.ProfilesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Result of locating which profile on a gateway owns a stored session ID. */
sealed interface SessionProfileLookup {
    /** Found in [profile] (null means the gateway's launch profile). */
    data class Found(val profile: String?) : SessionProfileLookup

    /** Every checked profile answered 404. */
    data object NotFound : SessionProfileLookup

    /** Gateway could not be reached or answered with a non-404 error. */
    data object Unresolved : SessionProfileLookup
}

/**
 * Finds which profile on [gateway] owns [sessionId], checking [preferred] first unless [skipPreferred] is true.
 * Only probes other profiles when [preferred] answers 404 (or was skipped); offline and non-404 failures return
 * [SessionProfileLookup.Unresolved] so callers do not stall or guess.
 */
suspend fun resolveSessionProfile(
    sessions: SessionsApi,
    profiles: ProfilesApi,
    gateway: GatewayUrl,
    sessionId: String,
    preferred: String?,
    skipPreferred: Boolean = false,
): SessionProfileLookup {
    if (!skipPreferred) {
        when (val first = sessions.totals(gateway, sessionId, profile = preferred)) {
            is ApiResult.Success -> return SessionProfileLookup.Found(preferred)
            is ApiResult.Failed -> if (first.status != 404) return SessionProfileLookup.Unresolved
            else -> return SessionProfileLookup.Unresolved
        }
    }
    val rosterResult = profiles.roster(gateway)
    val roster = (rosterResult as? ApiResult.Success)?.value
    val candidates = buildList<String?> {
        if (preferred != null) add(null)
        if (roster != null) {
            for (item in roster.profiles) {
                val name = item.name.takeIf { it.isNotBlank() } ?: continue
                if (name == preferred) continue
                if (roster.launchKnown && name == roster.launch) continue
                add(name)
            }
        }
    }.distinct()
    if (candidates.isEmpty()) {
        return if (roster != null) SessionProfileLookup.NotFound else SessionProfileLookup.Unresolved
    }
    val probed = coroutineScope {
        candidates.map { candidate ->
            async { candidate to sessions.totals(gateway, sessionId, profile = candidate) }
        }.awaitAll()
    }
    probed.firstOrNull { it.second is ApiResult.Success }?.let { (profile, _) ->
        return SessionProfileLookup.Found(profile)
    }
    val allNotFound = probed.all { (_, result) -> result is ApiResult.Failed && result.status == 404 }
    return if (allNotFound && roster != null) SessionProfileLookup.NotFound else SessionProfileLookup.Unresolved
}
