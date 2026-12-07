package dev.hermeskotlin.ui.sessions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.projects.FolderContents
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.rpc.RpcException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/** What the project's Files page shows: the folder [dir], and the way from the project's root down to it ([trail]). */
data class ProjectFilesState(
    val project: Project? = null,
    /** The project's folder, where Back stops going up. */
    val root: String? = null,
    /** The folder shown, absolute on the gateway. */
    val dir: String = "",
    /** The folders from [root] down to [dir], so the header can say where the page is. */
    val trail: List<String> = emptyList(),
    /** The folder's entries; null until its first answer. */
    val contents: FolderContents? = null,
    val loading: Boolean = false,
    val error: String? = null,
) {
    /** Where the page is, relative to the project's root: empty for the root itself. */
    val relativePath: String get() = trail.joinToString("/")
}

/**
 * The files under one project's folder on the gateway, as a browser: open it at the project's root, step into
 * a folder, go back up one. A folder is read through `complete.path`, so it works on an older gateway too;
 * a file is opened by the files page itself, on the gateway by its path.
 */
class ProjectFilesViewModel(private val projects: ProjectsApi) : ViewModel() {

    private val _state = MutableStateFlow(ProjectFilesState())
    val state: StateFlow<ProjectFilesState> = _state.asStateFlow()

    private var gateway: SavedGateway? = null
    private var profile: String? = null
    private var loadJob: Job? = null

    /** Opens [project]'s files at its root; a second call for the same project keeps the folder it was left in. */
    fun bind(gateway: SavedGateway, profile: String?, project: Project) {
        val root = project.path ?: return
        if (this.gateway == gateway && this.profile == profile && _state.value.project?.id == project.id) return
        this.gateway = gateway
        this.profile = profile
        _state.value = ProjectFilesState(project = project, root = root, dir = root)
        load()
    }

    /** Steps into the folder [name], in the one shown. */
    fun enter(name: String) {
        val current = _state.value
        val root = current.root ?: return
        val trail = current.trail + name
        _state.update { it.copy(trail = trail, dir = join(root, trail), contents = null, error = null) }
        load()
    }

    /** Goes back up one folder. False at the project's root, where the page closes instead. */
    fun up(): Boolean {
        val current = _state.value
        val root = current.root ?: return false
        if (current.trail.isEmpty()) return false
        val trail = current.trail.dropLast(1)
        _state.update { it.copy(trail = trail, dir = join(root, trail), contents = null, error = null) }
        load()
        return true
    }

    /** Reads the folder shown again, after a failure or a return to the page. */
    fun refresh() {
        if (_state.value.contents == null && !_state.value.loading) load()
    }

    fun retry() = load()

    private fun load() {
        val gateway = gateway ?: return
        val dir = _state.value.dir
        if (dir.isEmpty()) return
        loadJob?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        loadJob = viewModelScope.launch {
            try {
                val contents = projects.browse(profile, dir)
                _state.update { if (it.dir == dir) it.copy(contents = contents, loading = false) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val why = (e as? RpcException)?.message?.takeIf { it.isNotBlank() } ?: "The gateway couldn't read this folder."
                _state.update { if (it.dir == dir) it.copy(loading = false, error = why) else it }
            }
        }
    }

    companion object {
        /** [name] in [dir], with no doubled slash at a root written `/` or `~/`. */
        internal fun join(dir: String, trail: List<String>): String =
            (listOf(dir.trimEnd('/')) + trail).joinToString("/").replace("//", "/")
    }
}
