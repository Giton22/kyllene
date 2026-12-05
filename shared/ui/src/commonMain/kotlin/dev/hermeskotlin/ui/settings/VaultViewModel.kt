package dev.hermeskotlin.ui.settings

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.rpc.RpcTimeoutException
import dev.hermeskotlin.core.vault.LoginIdentifier
import dev.hermeskotlin.core.vault.VaultApi
import dev.hermeskotlin.core.vault.VaultLogin
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.Said
import dev.hermeskotlin.ui.sessions.said
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The Add login form's fields. Held by the view model so a rotation keeps what's typed, and emptied once the login
 * is saved, the form closes, or the page moves to another gateway or profile: the password is never kept longer
 * than the form shows it, and never written to the device.
 */
class VaultForm {
    val site = TextFieldState()
    val label = TextFieldState()
    val identifier = TextFieldState()
    val password = TextFieldState()
    val otp = TextFieldState()

    /** Whether Save can go: a site, an account and a password typed. */
    val complete: Boolean
        get() = site.text.isNotBlank() && identifier.text.isNotBlank() && password.text.isNotEmpty()

    fun clear() {
        site.clearText()
        label.clearText()
        identifier.clearText()
        password.clearText()
        otp.clearText()
    }
}

data class VaultUiState(
    /** Null until the first list comes. */
    val logins: List<VaultLogin>? = null,
    val loading: Boolean = false,
    /** Why the list couldn't be read, when there's none to show. */
    val error: String? = null,
    /** The Add login form is open. */
    val adding: Boolean = false,
    val identifierType: LoginIdentifier = LoginIdentifier.Email,
    val saving: Boolean = false,
    /** Why the login wasn't saved, under the form. */
    val formError: Said? = null,
    /** Logins with a remove in flight, by id. */
    val removing: Set<String> = emptySet(),
    /** A failure over the list: a remove refused, or a reload that failed while a list is showing. */
    val message: Said? = null,
)

/**
 * Settings › Saved logins: the logins in the vault of the gateway and profile the settings are for, adding one and
 * removing one. Every call is tied to the gateway and profile it was made for; a late answer after a switch is
 * dropped.
 */
class VaultViewModel(private val api: VaultApi, private val connection: GatewayConnection) : ViewModel() {

    val form = VaultForm()

    private val _state = MutableStateFlow(VaultUiState())
    val state: StateFlow<VaultUiState> = _state.asStateFlow()

    private var gateway: GatewayUrl? = null
    private var profile: String? = null

    /** Runs every call for the bound gateway and profile; cancelled on a switch so a late answer can't land in the next one's page. */
    private var binding: CoroutineScope = newBinding()

    /** Counts reads of the list, so only the newest one's answer lands. */
    private var loads = 0

    init {
        // React to link changes: sign-out or expiry clears the form and list; coming back reloads the vault.
        viewModelScope.launch {
            var lastConnected = (connection.state.value as? ConnectionState.Connected)?.gateway
            connection.state.drop(1).collect { now ->
                when (now) {
                    ConnectionState.Idle, ConnectionState.SessionExpired -> {
                        lastConnected = null
                        reset()
                    }
                    is ConnectionState.Connected -> {
                        if (gateway != null && now.gateway != gateway) {
                            reset()
                        } else if (lastConnected != now.gateway && now.gateway == gateway) {
                            refresh()
                        }
                        lastConnected = now.gateway
                    }
                    else -> lastConnected = null
                }
            }
        }
    }

    fun bind(gateway: SavedGateway, profile: String?) {
        val url = gateway.gatewayUrl
        if (this.gateway == url && this.profile == profile) {
            // Opened again: the vault may have changed elsewhere since (Desktop, the agent saving a login).
            if (!_state.value.loading) refresh()
            return
        }
        this.gateway = url
        this.profile = profile
        binding.cancel()
        binding = newBinding()
        form.clear()
        _state.value = VaultUiState()
        refresh()
    }

    fun refresh() {
        val url = gateway ?: return
        val profile = profile
        val load = ++loads
        _state.update { it.copy(loading = true, error = null) }
        binding.launch {
            val result = try {
                Result.success(api.logins(url, profile))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            _state.update { state ->
                // A later read is the one that counts.
                if (load != loads) return@update state
                result.fold(
                    onSuccess = { logins -> state.copy(logins = logins.sortedBy { it.label.lowercase() }, loading = false, error = null) },
                    onFailure = { e ->
                        val reason = e.message ?: e.toString()
                        if (state.logins == null) {
                            state.copy(loading = false, error = reason)
                        } else {
                            state.copy(loading = false, message = said(Res.string.vault_load_failed, detail = reason))
                        }
                    },
                )
            }
        }
    }

    fun openForm() {
        _state.update { it.copy(adding = true, formError = null) }
    }

    /** Closes the form and forgets what was typed in it. */
    fun closeForm() {
        if (_state.value.saving) return
        form.clear()
        _state.update { it.copy(adding = false, formError = null, identifierType = LoginIdentifier.Email) }
    }

    fun setIdentifierType(type: LoginIdentifier) = _state.update { it.copy(identifierType = type) }

    /** Saves the form's login to the vault, once: a second tap while it's saving does nothing. */
    fun save() {
        val url = gateway ?: return
        val profile = profile
        val state = _state.value
        if (state.saving || !form.complete) return
        val origin = VaultApi.origin(form.site.text.toString())
        if (origin == null) {
            _state.update { it.copy(formError = said(Res.string.vault_site_invalid)) }
            return
        }
        val label = form.label.text.toString().trim().ifEmpty { VaultApi.host(origin) }
        val identifier = form.identifier.text.toString().trim()
        val password = form.password.text.toString()
        val otp = form.otp.text.toString().trim().ifEmpty { null }
        val type = state.identifierType
        _state.update { it.copy(saving = true, formError = null, message = null) }
        binding.launch {
            val failure = try {
                api.addLogin(url, profile, label, origin, type, identifier, password, otp)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            if (failure == null) {
                form.clear()
                _state.update { it.copy(saving = false, adding = false, identifierType = LoginIdentifier.Email) }
                refresh()
            } else {
                // What was typed stays, to fix and send again.
                _state.update { it.copy(saving = false, formError = said(Res.string.vault_add_failed, detail = failure.message)) }
                // No answer doesn't mean not saved: the list says whether it was.
                if (failure is RpcTimeoutException) refresh()
            }
        }
    }

    /** Removes [login] from the vault, once; only the gateway's own logins can be. */
    fun remove(login: VaultLogin) {
        val url = gateway ?: return
        val profile = profile
        if (!login.removable || login.id in _state.value.removing) return
        _state.update { it.copy(removing = it.removing + login.id, message = null) }
        binding.launch {
            val failure = try {
                // False: it was gone already, which the list should say too.
                api.remove(url, profile, login.id)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            if (failure == null) {
                // Drop any list read that started before this delete finished, and re-read if one was running.
                loads++
                var wasLoading = false
                _state.update { state ->
                    wasLoading = state.loading
                    state.copy(
                        removing = state.removing - login.id,
                        loading = false,
                        logins = state.logins?.filterNot { it.id == login.id },
                    )
                }
                if (wasLoading) refresh()
            } else {
                _state.update { state ->
                    state.copy(
                        removing = state.removing - login.id,
                        message = said(Res.string.vault_remove_failed, login.label, detail = failure.message),
                    )
                }
            }
        }
    }

    override fun onCleared() {
        form.clear()
    }

    private fun reset() {
        gateway = null
        profile = null
        binding.cancel()
        binding = newBinding()
        form.clear()
        _state.value = VaultUiState()
    }

    private fun newBinding(): CoroutineScope =
        CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))
}
