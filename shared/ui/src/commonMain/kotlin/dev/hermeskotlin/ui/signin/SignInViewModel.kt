package dev.hermeskotlin.ui.signin

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.BrowserSignIn
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.gateway.GatewayProbe
import dev.hermeskotlin.core.gateway.ProbeResult
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.ui.sessions.PART_FILTERS
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The ways in the gateway offers. Until its status answers, the password form shows, as before browser sign-in. */
data class SignInMethods(val password: Boolean = true, val browser: Boolean = false)

/** Why a sign-in didn't work; the screen words it. */
sealed interface SignInError {
    data object MissingFields : SignInError
    data object WrongCredentials : SignInError
    data object Rejected : SignInError
    data object RateLimited : SignInError

    /** [message] is what the network said, shown as it is. */
    data class Unreachable(val message: String) : SignInError

    /** The gateway's own message, shown as it is. */
    data class Gateway(val message: String) : SignInError
}

data class SignInUiState(
    val signingIn: Boolean = false,
    /** The browser is open on the gateway's sign-in page and the app waits for it to come back. */
    val waitingForBrowser: Boolean = false,
    /** Android won't let the browser hand the sign-in back (battery usage Restricted); shown while it's waited for. */
    val batteryRestricted: Boolean = false,
    val error: SignInError? = null,
    /** The gateway just signed in to. The view model outlives one sign-in screen, so the screen checks it's its own. */
    val signedInUrl: String? = null,
    val methods: SignInMethods = SignInMethods(),
)

class SignInViewModel(
    private val auth: AuthApi,
    private val probe: GatewayProbe,
    private val browserSignIn: BrowserSignIn,
    private val listPrefs: ChatListPrefsStore? = null,
    private val cache: OfflineCache? = null,
) : ViewModel() {

    val username = TextFieldState()
    val password = TextFieldState()

    private val _state = MutableStateFlow(SignInUiState())
    val state: StateFlow<SignInUiState> = _state.asStateFlow()

    private var loadedUrl: String? = null
    private var methodsKnown = false
    private var browserJob: Job? = null

    init {
        viewModelScope.launch {
            browserSignIn.restricted.collect { restricted -> _state.update { it.copy(batteryRestricted = restricted) } }
        }
    }

    /**
     * Shows [gateway]'s sign-in: another gateway's unfinished one is dropped, and the gateway is asked which ways in
     * it offers. When it can't be asked, both show, and the next visit asks again.
     */
    fun load(gateway: SavedGateway) {
        if (loadedUrl != gateway.url) {
            loadedUrl = gateway.url
            methodsKnown = false
            browserJob?.cancel()
            browserJob = null
            _state.value = SignInUiState(batteryRestricted = _state.value.batteryRestricted)
        }
        if (methodsKnown) return
        viewModelScope.launch {
            val status = (probe.probe(gateway.gatewayUrl) as? ProbeResult.Reachable)?.status
            if (loadedUrl != gateway.url) return@launch
            methodsKnown = status != null && (status.supportsPasswordLogin || status.supportsNativeSignIn)
            val methods = if (status == null || !methodsKnown) SignInMethods(password = true, browser = true)
            else SignInMethods(password = status.supportsPasswordLogin, browser = status.supportsNativeSignIn)
            _state.update { it.copy(methods = methods) }
        }
    }

    fun signIn(gateway: SavedGateway) {
        val user = username.text.toString().trim()
        val pass = password.text.toString()
        if (user.isEmpty() || pass.isEmpty()) {
            _state.update { it.copy(error = SignInError.MissingFields) }
            return
        }
        if (_state.value.signingIn) return

        _state.update { it.copy(signingIn = true, error = null) }
        viewModelScope.launch {
            forgetLastSignIn(gateway)
            val result = auth.signIn(gateway.gatewayUrl, gateway.provider, user, pass)
            if (result is ApiResult.Success) password.clearText()
            finish(gateway, result, wrongCredentials = SignInError.WrongCredentials)
        }
    }

    /** Opens the gateway's sign-in page through [openBrowser] and waits for it to send the browser back. */
    fun signInWithBrowser(gateway: SavedGateway, openBrowser: (String) -> Unit) {
        if (_state.value.signingIn) return
        _state.update { it.copy(signingIn = true, waitingForBrowser = true, error = null) }
        browserJob = viewModelScope.launch {
            forgetLastSignIn(gateway)
            // The gateway picks the provider, or asks in the page when it has several.
            finish(gateway, browserSignIn.signIn(gateway.gatewayUrl, provider = null, openBrowser), wrongCredentials = SignInError.Rejected)
        }
    }

    /**
     * Drops what the list of all profiles saved from [gateway]: somebody else may be signing in now. A sign-in that ran out,
     * unlike one signed out of, left it there. It goes before the new one is sent, as the app opens the chats of a sign-in once
     * it is stored, also when it was closed in between.
     */
    private suspend fun forgetLastSignIn(gateway: SavedGateway) {
        listPrefs?.forgetProfiles(gateway.gatewayUrl)
        cache?.forgetLists(gateway.gatewayUrl, PART_FILTERS)
    }

    /** The user closed the browser without finishing: stop waiting for it. */
    fun cancelBrowser() {
        browserJob?.cancel()
        browserJob = null
        _state.update { it.copy(signingIn = false, waitingForBrowser = false) }
    }

    /** A sign-in that ends after its gateway's screen went away changes nothing on screen. */
    private fun finish(gateway: SavedGateway, result: ApiResult<Unit>, wrongCredentials: SignInError) {
        if (loadedUrl != gateway.url) return
        _state.update {
            val done = it.copy(signingIn = false, waitingForBrowser = false)
            when (result) {
                is ApiResult.Success -> done.copy(signedInUrl = gateway.url)
                ApiResult.InvalidCredentials -> done.copy(error = wrongCredentials)
                ApiResult.RateLimited -> done.copy(error = SignInError.RateLimited)
                is ApiResult.Unavailable -> done.copy(error = SignInError.Unreachable(result.message))
                is ApiResult.Failed -> done.copy(error = SignInError.Gateway(result.message))
                ApiResult.SessionExpired -> done.copy(error = SignInError.Rejected)
            }
        }
    }

    fun consumeSignedIn() {
        _state.update { it.copy(signedInUrl = null) }
    }
}
