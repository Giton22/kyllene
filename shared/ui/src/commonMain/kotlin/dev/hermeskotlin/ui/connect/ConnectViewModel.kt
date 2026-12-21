package dev.hermeskotlin.ui.connect

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.gateway.AccessToken
import dev.hermeskotlin.core.gateway.AccessTokens
import dev.hermeskotlin.core.gateway.ClientCertAliases
import dev.hermeskotlin.core.gateway.GatewayProbe
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.InvalidGatewayUrlException
import dev.hermeskotlin.core.gateway.PangolinAccessToken
import dev.hermeskotlin.core.gateway.ProbeResult
import dev.hermeskotlin.core.gateway.accessHostKey
import dev.hermeskotlin.core.gateway.clientCertAliasFor
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ConnectUiState(
    val testing: Boolean = false,
    /** Why the address isn't one; the screen words it. */
    val urlError: InvalidGatewayUrlException? = null,
    val accessError: AccessTokenProblem? = null,
    val pangolinError: AccessTokenProblem? = null,
    val result: ProbeResult? = null,
)

/** What's wrong with the service token typed. */
enum class AccessTokenProblem {
    /** One of the Client ID and the Client Secret is filled in, the other blank. */
    HalfFilled,
}

class ConnectViewModel(
    private val probe: GatewayProbe,
    private val access: AccessTokens,
    private val certs: ClientCertAliases,
    private val gateways: GatewayRepository,
) : ViewModel() {

    val url = TextFieldState()

    /** A Cloudflare Access service token, for a gateway behind Access. Both blank: keep the one saved for the host. */
    val accessClientId = TextFieldState()
    val accessClientSecret = TextFieldState()

    /** A Pangolin resource access token, for a gateway behind Pangolin. Both blank: keep the one saved for the host. */
    val pangolinAccessTokenId = TextFieldState()
    val pangolinAccessTokenSecret = TextFieldState()

    private val _state = MutableStateFlow(ConnectUiState())
    val state: StateFlow<ConnectUiState> = _state.asStateFlow()

    private val _accessSaved = MutableStateFlow(false)

    /** Whether a service token is saved for the address typed, so blank fields keep using it. */
    val accessSaved: StateFlow<Boolean> = _accessSaved.asStateFlow()

    private val _pangolinSaved = MutableStateFlow(false)

    /** Whether a Pangolin access token is saved for the address typed, so blank fields keep using it. */
    val pangolinSaved: StateFlow<Boolean> = _pangolinSaved.asStateFlow()

    private val _certAlias = MutableStateFlow<String?>(null)

    /** The client certificate picked for the address typed, shown by its system-store alias. */
    val certAlias: StateFlow<String?> = _certAlias.asStateFlow()

    private var probeJob: Job? = null
    private var lookupJob: Job? = null

    /** The last access or Pangolin token forget in flight; reads and probes wait for it. */
    private var tokenJob: Job? = null

    /** The last certificate pick being stored; the probe waits for it so it presents what was just picked. */
    private var certJob: Job? = null

    fun forgetAccessToken() = forgetToken({ access.set(it, null) }, { _accessSaved.value = false })

    fun forgetPangolinAccessToken() = forgetToken({ access.setPangolin(it, null) }, { _pangolinSaved.value = false })

    private fun forgetToken(clear: suspend (String) -> Unit, clearSaved: () -> Unit) {
        val host = GatewayUrl.parseOrNull(url.text.toString())?.host ?: return
        val hostKey = accessHostKey(host)
        lookupJob?.cancel()
        val previous = tokenJob
        tokenJob = viewModelScope.launch {
            previous?.join()
            clear(host)
            if (GatewayUrl.parseOrNull(url.text.toString())?.host?.let(::accessHostKey) == hostKey) {
                clearSaved()
            }
        }
    }

    /** Remembers the picked certificate for the address typed, so the probe, the sign-in and the chat present it. */
    fun pickClientCert(alias: String) = setClientCert(alias)

    /** Goes back to presenting no certificate to the address typed. */
    fun clearClientCert() = setClientCert(null)

    /**
     * A saved address takes the pick on its saved gateway, which the sign-in then keeps; only a host not saved
     * yet holds it as a pending pick until the sign-in saves it. Certificates are picked per host, so a new path or
     * port on a saved host goes on the gateway whose certificate that host uses: a pending pick there would shadow
     * every saved gateway on the host, and clearing one would leave the saved certificate in place.
     */
    private fun setClientCert(alias: String?) {
        val gatewayUrl = GatewayUrl.parseOrNull(url.text.toString())
        _certAlias.value = alias.takeIf { gatewayUrl != null }
        if (gatewayUrl == null) return
        val previous = certJob
        certJob = viewModelScope.launch {
            previous?.join()
            val list = gateways.all()
            val host = accessHostKey(gatewayUrl.host)
            val sameHost = list.gateways.filter { GatewayUrl.parseOrNull(it.url)?.host?.let(::accessHostKey) == host }
            val saved = list.find(gatewayUrl.value) ?: sameHost.firstOrNull { it.clientCertAlias != null } ?: sameHost.firstOrNull()
            if (saved != null) {
                gateways.setClientCert(saved.url, alias)
                certs.set(gatewayUrl.host, null)
            } else {
                certs.set(gatewayUrl.host, alias)
            }
        }
    }

    fun testConnection() {
        val gatewayUrl = try {
            GatewayUrl.parse(url.text.toString())
        } catch (e: InvalidGatewayUrlException) {
            _state.value = ConnectUiState(urlError = e)
            return
        }
        val clientId = accessClientId.text.trimToken()
        val clientSecret = accessClientSecret.text.trimToken()
        val accessHalfFilled = clientId.isEmpty() != clientSecret.isEmpty()
        val pangolinId = pangolinAccessTokenId.text.trimToken()
        val pangolinSecret = pangolinAccessTokenSecret.text.trimToken()
        val pangolinHalfFilled = pangolinId.isEmpty() != pangolinSecret.isEmpty()
        if (accessHalfFilled || pangolinHalfFilled) {
            _state.value = ConnectUiState(
                accessError = if (accessHalfFilled) AccessTokenProblem.HalfFilled else null,
                pangolinError = if (pangolinHalfFilled) AccessTokenProblem.HalfFilled else null,
            )
            return
        }

        probeJob?.cancel()
        _state.value = ConnectUiState(testing = true)
        probeJob = viewModelScope.launch {
            tokenJob?.join()
            // Saved before the probe, so the probe, the sign-in and the chat all go through Access / Pangolin with them.
            if (clientId.isNotEmpty() || pangolinId.isNotEmpty()) {
                lookupJob?.cancel()
                if (clientId.isNotEmpty()) {
                    access.set(gatewayUrl.host, AccessToken(clientId, clientSecret))
                    _accessSaved.value = access.get(gatewayUrl.host) != null
                    accessClientId.clearText()
                    accessClientSecret.clearText()
                }
                if (pangolinId.isNotEmpty()) {
                    access.setPangolin(gatewayUrl.host, PangolinAccessToken(pangolinId, pangolinSecret))
                    _pangolinSaved.value = access.getPangolin(gatewayUrl.host) != null
                    pangolinAccessTokenId.clearText()
                    pangolinAccessTokenSecret.clearText()
                }
            }
            certJob?.join()
            val result = probe.probe(gatewayUrl)
            _state.update { it.copy(testing = false, result = result) }
        }
    }

    /** Typing invalidates the previous result, and looks up what the new address already has picked or saved. */
    fun onUrlEdited() {
        if (_state.value.testing || _state.value.result != null || _state.value.urlError != null || _state.value.accessError != null || _state.value.pangolinError != null) {
            probeJob?.cancel()
            _state.value = ConnectUiState()
        }
        val host = GatewayUrl.parseOrNull(url.text.toString())?.host
        lookupJob?.cancel()
        lookupJob = viewModelScope.launch {
            val pendingToken = tokenJob
            pendingToken?.join()
            val accessFound = host != null && access.get(host) != null
            val pangolinFound = host != null && access.getPangolin(host) != null
            if (tokenJob === pendingToken) {
                _accessSaved.value = accessFound
                _pangolinSaved.value = pangolinFound
            }
            // Pending picks first, then the saved gateways: retyping a saved address shows its certificate.
            // A pick made meanwhile is stored first and shows itself, so this never shows the one it replaced.
            val pick = certJob
            pick?.join()
            val alias = host?.let { clientCertAliasFor(it, certs, gateways.all().gateways) }
            if (certJob === pick) _certAlias.value = alias
        }
    }
}

private fun CharSequence.trimToken(): String =
    trim { it.isWhitespace() || it == '\u00A0' || it == '\u200B' || it == '\uFEFF' }.toString()
