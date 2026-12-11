package dev.hermeskotlin.ui.plugins

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.plugins.DashboardPlugin
import dev.hermeskotlin.core.plugins.GENUI_PLUGIN
import dev.hermeskotlin.core.plugins.PluginsApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PluginsUiState(
    /** The gateway's dashboard plugins; null until the first answer. */
    val plugins: List<DashboardPlugin>? = null,
    val error: String? = null,
    val sessionExpired: Boolean = false,
    val owner: Pair<GatewayUrl, String?>? = null,
) {
    /** Plugins with an in-app destination, in the gateway’s own order. */
    val openable: List<DashboardPlugin> get() = plugins.orEmpty().filter { it.openPath != null || it.name == GENUI_PLUGIN }
}

/** The gateway's dashboard plugins with a page — Kanban, Achievements — one tap from a view. */
class PluginsViewModel(private val api: PluginsApi) : ViewModel() {

    private val _state = MutableStateFlow(PluginsUiState())
    val state: StateFlow<PluginsUiState> = _state.asStateFlow()

    private var gateway: SavedGateway? = null
    private var profile: String? = null
    private var loadJob: Job? = null

    fun bind(gateway: SavedGateway, profile: String?) {
        if (this.gateway == gateway && this.profile == profile) return
        this.gateway = gateway
        this.profile = profile
        _state.value = PluginsUiState(owner = gateway.gatewayUrl to profile)
        refresh()
    }

    fun refresh() {
        val url = gateway?.gatewayUrl ?: return
        val requestProfile = profile
        loadJob?.cancel()
        _state.update { it.copy(error = null) }
        loadJob = viewModelScope.launch {
            val result = api.list(url, requestProfile)
            ensureActive()
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> state.copy(plugins = result.value)
                    else -> state.copy(
                        error = result.errorMessage,
                        sessionExpired = result == ApiResult.SessionExpired,
                    )
                }
            }
        }
    }

    /** Clears the expiry flag once a screen has acted on it; the view model outlives the screen, so
     *  leaving it set would bounce the next mount after a fresh sign-in. */
    fun consumeSessionExpired() = _state.update { it.copy(sessionExpired = false) }
}
