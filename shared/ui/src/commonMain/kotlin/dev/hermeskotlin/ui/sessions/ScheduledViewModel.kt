package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.cron.CronApi
import dev.hermeskotlin.core.cron.CronJob
import dev.hermeskotlin.core.cron.CronJobDraft
import dev.hermeskotlin.core.cron.DeliveryTarget
import dev.hermeskotlin.core.cron.Routines
import dev.hermeskotlin.core.cron.isRoutineOf
import dev.hermeskotlin.core.cron.routineTitle
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.models.ModelOption
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.chat.ModelPickerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

data class ScheduledUiState(
    val jobs: List<CronJob> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    /** The job whose page is open; null shows the job list. */
    val openJobId: String? = null,
    val runs: List<SessionSummary> = emptyList(),
    val runsLoading: Boolean = false,
    val runsError: String? = null,
    /** A pause, resume or run-now request is in flight. */
    val busy: Boolean = false,
    val message: Said? = null,
    val sessionExpired: Boolean = false,
    /** The job form, for a new job or an existing one; null when it isn't open. */
    val editor: JobEditor? = null,
    val deliveryTargets: List<DeliveryTarget> = listOf(LOCAL_DELIVERY),
    /** The open job is waiting for its delete to be confirmed. */
    val confirmingDelete: Boolean = false,
) {
    val openJob: CronJob? get() = jobs.firstOrNull { it.id == openJobId }
}

/** The job form's state outside its three text fields, which live on the view model. */
data class JobEditor(
    /** Null for a new job. */
    val jobId: String? = null,
    val deliver: String = LOCAL_DELIVERY.id,
    /** The model its runs use, and its provider; null runs them on the profile's default. */
    val model: String? = null,
    val provider: String? = null,
    /** The endpoint a CLI-pinned job's runs call; it isn't shown, and goes when the model is picked or cleared. */
    val baseUrl: String? = null,
    val saving: Boolean = false,
    val error: Said? = null,
) {
    val isNew: Boolean get() = jobId == null
}

/** The bot whose routines a page shows: its profile and the name it goes by. */
data class RoutineOwner(val profile: String, val label: String)

/** Saving only, the gateway's own fallback; its name here is English, and screens say it in the user's language. */
internal val LOCAL_DELIVERY = DeliveryTarget(id = "local", name = "Local (save only)")

/**
 * Scheduled jobs and their runs. A run is an ordinary session, so opening one is just opening a
 * chat; the job page is where those chats are reached from. Bound to a [RoutineOwner], it is that
 * bot's Routines instead: only its jobs, and new ones made in its own cron store, named and delivered
 * the way Bot Mode's are ([Routines]).
 */
class ScheduledViewModel(
    private val api: CronApi,
    private val connection: GatewayConnection,
    private val models: ModelsApi,
) : ViewModel(), ScheduledActions {

    val name = TextFieldState()
    val prompt = TextFieldState()
    val schedule = TextFieldState()

    /** The run last opened from the page, marked when it comes back (a desktop puts the page away for the run). */
    var lastOpenedRun by mutableStateOf<String?>(null)

    private val _state = MutableStateFlow(ScheduledUiState())
    val state: StateFlow<ScheduledUiState> = _state.asStateFlow()

    private var gateway: SavedGateway? = null
    private var runsJob: Job? = null

    /** The bot whose routines these are; null for every scheduled job. */
    private var owner: RoutineOwner? = null

    /** The page is on screen; it only follows the gateway's changes then. */
    private var visible = false

    /** Counts the times the form opened or closed, so a save that outlives its form can tell. */
    private var editorGeneration = 0

    init {
        observeServerChanges()
    }

    fun bind(gateway: SavedGateway, owner: RoutineOwner? = null) {
        if (this.gateway == gateway && this.owner == owner) return
        this.gateway = gateway
        this.owner = owner
        editorGeneration++
        _state.value = ScheduledUiState()
        _modelPicker.value = ModelPickerState()
        modelsOf = null
        refresh()
    }

    /**
     * Whether the page shows. This view model outlives it, and each read brings every job with its whole prompt, so
     * out of sight nothing is read; coming into sight reads what changed meanwhile.
     */
    fun setVisible(visible: Boolean) {
        val was = this.visible
        this.visible = visible
        // Just bound, the first read is on its way already.
        if (visible && !was && !_state.value.loading) refresh()
    }

    /** Refetches the jobs, and the open job's runs. */
    override fun refresh() {
        val url = gateway?.gatewayUrl ?: return
        val owner = owner
        viewModelScope.launch {
            val result = api.jobs(url)
            if (gateway?.gatewayUrl != url || this@ScheduledViewModel.owner != owner) return@launch
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> state.copy(
                        jobs = result.value.filter { owner == null || it.isRoutineOf(owner.profile) },
                        loading = false,
                        error = null,
                    )
                    else -> state.copy(
                        loading = false,
                        error = result.errorMessage.takeIf { state.jobs.isEmpty() },
                        sessionExpired = result == ApiResult.SessionExpired,
                    )
                }
            }
        }
        _state.value.openJobId?.let(::loadRuns)
    }

    override fun openJob(jobId: String) {
        _state.update { it.copy(openJobId = jobId, runs = emptyList(), runsError = null) }
        loadRuns(jobId)
    }

    override fun closeJob() {
        runsJob?.cancel()
        _state.update { it.copy(openJobId = null, runs = emptyList(), runsLoading = false, runsError = null) }
    }

    override fun togglePaused() {
        val job = _state.value.openJob ?: return
        act(if (job.paused) Res.string.sessions_job_resume_failed else Res.string.sessions_job_pause_failed) { url ->
            if (job.paused) api.resume(url, job.id, job.profile) else api.pause(url, job.id, job.profile)
        }
    }

    override fun runNow() {
        val job = _state.value.openJob ?: return
        act(Res.string.sessions_job_run_failed, success = Res.string.sessions_job_run_started) { url -> api.trigger(url, job.id, job.profile) }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** Clears the expiry flag once a screen has acted on it; the view model outlives the screen, so
     *  leaving it set would bounce the next mount after a fresh sign-in. */
    fun consumeSessionExpired() = _state.update { it.copy(sessionExpired = false) }

    override fun newJob() {
        name.setTextAndPlaceCursorAtEnd("")
        prompt.setTextAndPlaceCursorAtEnd("")
        schedule.setTextAndPlaceCursorAtEnd("")
        editorGeneration++
        // A bot's routine reports to the bot by default, which reads it and answers there.
        _state.update { it.copy(editor = JobEditor(deliver = if (owner != null) Routines.BOT_CHAT_DELIVERY else LOCAL_DELIVERY.id)) }
        opened = formNow()
        loadDeliveryTargets()
    }

    override fun editJob() {
        val job = _state.value.openJob ?: return
        // A routine's tag isn't the user's to edit: it's put back on save.
        name.setTextAndPlaceCursorAtEnd(if (Routines.taggedBot(job.name) != null) job.routineTitle else job.name)
        prompt.setTextAndPlaceCursorAtEnd(job.prompt)
        schedule.setTextAndPlaceCursorAtEnd(job.editableSchedule)
        editorGeneration++
        // A provider or endpoint without a model still pins the job's runs, so the form shows it and can clear it.
        val editor = JobEditor(
            jobId = job.id,
            deliver = job.deliver ?: LOCAL_DELIVERY.id,
            model = job.model.orNone(),
            provider = job.provider.orNone(),
            baseUrl = job.baseUrl.orNone(),
        )
        _state.update { it.copy(editor = editor) }
        opened = formNow()
        loadDeliveryTargets()
    }

    fun closeEditor() {
        editorGeneration++
        opened = null
        _state.update { it.copy(editor = null) }
    }

    /** What the form opened with; kept here, as the form outlives the page put away for a chat. */
    private var opened: List<String?>? = null

    private fun formNow() = listOf(
        prompt.text.toString(), schedule.text.toString(), name.text.toString(),
        _state.value.editor?.deliver, _state.value.editor?.model, _state.value.editor?.provider, _state.value.editor?.baseUrl,
    )

    /** Whether the open form holds changes that leaving it would drop. */
    fun editorChanged(): Boolean = opened?.let { it != formNow() } ?: false

    fun setDeliver(target: String) = _state.update { state -> state.copy(editor = state.editor?.copy(deliver = target, error = null)) }

    /** Runs the job on [model]; it's sent when the job is saved. */
    fun setModel(model: ModelOption) =
        _state.update { state -> state.copy(editor = state.editor?.copy(model = model.id, provider = model.provider, baseUrl = null, error = null)) }

    /** Runs the job on its profile's default model again. */
    fun clearModel() = _state.update { state -> state.copy(editor = state.editor?.copy(model = null, provider = null, baseUrl = null, error = null)) }

    private val _modelPicker = MutableStateFlow(ModelPickerState())

    /** The models the open form's job can run on, from the profile its job is in. */
    val modelPicker: StateFlow<ModelPickerState> = _modelPicker.asStateFlow()

    /** Reads the models of the profile the open form's job runs as (its own, or this page's bot for a new one). */
    fun loadModels() {
        val editor = _state.value.editor ?: return
        val profile = editor.jobId?.let { id -> _state.value.jobs.firstOrNull { it.id == id }?.profile } ?: owner?.profile
        val generation = editorGeneration
        // Another profile's list mustn't show while this one's loads.
        if (modelsOf != profile) _modelPicker.value = ModelPickerState()
        modelsOf = profile
        _modelPicker.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val current = { generation == editorGeneration && modelsOf == profile }
            try {
                val catalog = models.options(profile = profile)
                if (current()) _modelPicker.update { it.copy(catalog = catalog, loading = false) }
                val prices = try {
                    models.missingPrices(catalog, profile = profile)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (prices != null && current()) _modelPicker.update { it.copy(catalog = it.catalog?.withPrices(prices)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current()) _modelPicker.update { it.copy(loading = false, error = e.message ?: getString(Res.string.bots_models_load_failed)) }
            }
        }
    }

    /** The profile [modelPicker] is for; null for the launch profile. */
    private var modelsOf: String? = null

    /** Creates the job, or sends an existing job only the fields that changed. */
    fun saveJob() {
        val url = gateway?.gatewayUrl ?: return
        val editor = _state.value.editor ?: return
        if (editor.saving) return
        val existing = editor.jobId?.let { id -> _state.value.jobs.firstOrNull { it.id == id } }
        val title = name.text.toString().trim()
        // Whose routine it is, when it's one: kept from the job, or this page's bot for a new one.
        val routineOf = existing?.let { Routines.taggedBot(it.name) } ?: owner?.profile?.takeIf { existing == null }
        val draft = CronJobDraft(
            name = if (routineOf != null && title.isNotEmpty()) Routines.name(routineOf, title) else title,
            prompt = prompt.text.toString().trim(),
            schedule = schedule.text.toString().trim(),
            deliver = editor.deliver,
            model = editor.model,
            provider = editor.provider,
        )
        val problem = when {
            // Removed elsewhere while the form was open; saving would quietly create it again.
            editor.jobId != null && existing == null -> said(Res.string.sessions_job_gone)
            routineOf != null && title.isEmpty() -> said(Res.string.sessions_job_needs_name)
            draft.prompt.isEmpty() -> said(Res.string.sessions_job_needs_prompt)
            draft.schedule.isEmpty() && (existing == null || existing.editableSchedule.isNotEmpty()) -> said(Res.string.sessions_job_needs_schedule)
            else -> null
        }
        if (problem != null) {
            _state.update { it.copy(editor = editor.copy(error = problem)) }
            return
        }
        _state.update { it.copy(editor = editor.copy(saving = true, error = null)) }
        val savedTo = gateway
        val generation = editorGeneration
        val owner = owner
        viewModelScope.launch {
            val result = if (existing == null) {
                // A bot's routine goes in the bot's own store, so it runs as the bot.
                api.create(url, draft, profile = owner?.profile).withProfile(owner?.profile)
            } else {
                val changes = buildMap {
                    if (draft.name != existing.name) put("name", draft.name)
                    if (draft.prompt != existing.prompt.trim()) put("prompt", draft.prompt)
                    if (draft.schedule.isNotEmpty() && draft.schedule != existing.editableSchedule) put("schedule", draft.schedule)
                    if (draft.deliver != (existing.deliver ?: LOCAL_DELIVERY.id)) put("deliver", draft.deliver)
                    // All go together: a model kept with another provider's name would be looked up there, and a kept
                    // endpoint would still be called (v0.23.2+ refuse a provider that doesn't match it). Empty clears.
                    val existingBaseUrl = existing.baseUrl.orNone()
                    if (draft.model != existing.model.orNone() || draft.provider != existing.provider.orNone() || editor.baseUrl != existingBaseUrl) {
                        put("model", draft.model.orEmpty())
                        put("provider", draft.provider.orEmpty())
                        if (existingBaseUrl != null) put("base_url", editor.baseUrl.orEmpty())
                    }
                }
                if (changes.isEmpty()) ApiResult.Success(existing) else api.update(url, existing.id, changes, existing.profile).withProfile(existing.profile)
            }
            // Signed in to a different gateway since; this result belongs to the old one.
            if (gateway != savedTo) return@launch
            // The form was closed or reopened while saving: report the outcome, but leave the page alone.
            val formOpen = generation == editorGeneration
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> {
                        val saved = result.value
                        val known = state.jobs.any { it.id == saved.id }
                        val jobs = if (known) state.jobs.map { if (it.id == saved.id) saved else it } else listOf(saved) + state.jobs
                        val message = said(
                            when {
                                owner != null && existing == null -> Res.string.sessions_routine_scheduled
                                owner != null -> Res.string.sessions_routine_saved
                                existing == null -> Res.string.sessions_job_scheduled
                                else -> Res.string.sessions_job_saved
                            },
                        )
                        if (formOpen) {
                            state.copy(
                                editor = null,
                                jobs = jobs,
                                openJobId = saved.id,
                                runs = if (state.openJobId == saved.id) state.runs else emptyList(),
                                message = message,
                            )
                        } else {
                            state.copy(jobs = jobs, message = message)
                        }
                    }
                    else -> if (formOpen) {
                        state.copy(
                            editor = state.editor?.copy(saving = false, error = result.errorMessage.verbatim()),
                            sessionExpired = result == ApiResult.SessionExpired,
                        )
                    } else {
                        state.copy(
                            message = said(Res.string.sessions_job_save_failed, detail = result.errorMessage),
                            sessionExpired = result == ApiResult.SessionExpired,
                        )
                    }
                }
            }
            if (formOpen) (result as? ApiResult.Success)?.value?.let { if (existing == null) loadRuns(it.id) }
        }
    }

    override fun askDelete() = _state.update { it.copy(confirmingDelete = it.openJob != null) }

    override fun cancelDelete() = _state.update { it.copy(confirmingDelete = false) }

    override fun deleteJob() {
        val url = gateway?.gatewayUrl ?: return
        val owner = owner
        val job = _state.value.openJob ?: return
        _state.update { it.copy(confirmingDelete = false, busy = true) }
        viewModelScope.launch {
            val result = api.delete(url, job.id, job.profile)
            if (gateway?.gatewayUrl != url || this@ScheduledViewModel.owner != owner) return@launch
            if (result is ApiResult.Success && _state.value.openJobId == job.id) closeJob()
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> state.copy(
                        busy = false,
                        jobs = state.jobs.filterNot { it.id == job.id },
                        message = said(if (owner != null) Res.string.sessions_routine_deleted else Res.string.sessions_job_deleted),
                    )
                    else -> state.copy(
                        busy = false,
                        message = said(Res.string.sessions_job_delete_failed, detail = result.errorMessage),
                        sessionExpired = result == ApiResult.SessionExpired,
                    )
                }
            }
        }
    }

    /**
     * Places the job's replies can go; on failure the form still offers local delivery. A bot's routine
     * can also report into the bot's own chat, first since that's the point of having one.
     */
    private fun loadDeliveryTargets() {
        val url = gateway?.gatewayUrl ?: return
        val owner = owner
        // Named on screen by deliveryLabel, in the user's language.
        val botChat = owner?.let { DeliveryTarget(id = Routines.BOT_CHAT_DELIVERY, name = it.label) }
        _state.update { it.copy(deliveryTargets = listOfNotNull(botChat) + it.deliveryTargets.filterNot { t -> t.id == Routines.BOT_CHAT_DELIVERY }) }
        viewModelScope.launch {
            val result = api.deliveryTargets(url, owner?.profile)
            if (result is ApiResult.Success && result.value.isNotEmpty()) {
                // The gateway lists every bot's chat too (`bot-chat:<profile>`); this bot's own is the one above.
                val others = result.value.filterNot { owner != null && it.id.equals("${Routines.BOT_CHAT_DELIVERY}:${owner.profile}", ignoreCase = true) }
                _state.update { it.copy(deliveryTargets = listOfNotNull(botChat) + others) }
            }
        }
    }

    /** Calls a job action and swaps in the job record the server returns. */
    private fun act(failure: StringResource, success: StringResource? = null, call: suspend (GatewayUrl) -> ApiResult<CronJob>) {
        val url = gateway?.gatewayUrl ?: return
        if (_state.value.busy) return
        val before = _state.value.openJob
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = call(url).withProfile(before?.profile)
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> state.copy(
                        busy = false,
                        jobs = state.jobs.map { if (it.id == result.value.id) result.value else it },
                        message = success?.let { said(it) },
                    )
                    else -> state.copy(
                        busy = false,
                        message = said(failure, detail = result.errorMessage),
                        sessionExpired = result == ApiResult.SessionExpired,
                    )
                }
            }
            if (result is ApiResult.Success) _state.value.openJobId?.let(::loadRuns)
        }
    }

    private fun loadRuns(jobId: String) {
        val url = gateway?.gatewayUrl ?: return
        val profile = _state.value.jobs.firstOrNull { it.id == jobId }?.profile
        runsJob?.cancel()
        _state.update { it.copy(runsLoading = it.runs.isEmpty()) }
        runsJob = viewModelScope.launch {
            val result = api.runs(url, jobId, profile = profile)
            _state.update { state ->
                if (state.openJobId != jobId) return@update state
                when (result) {
                    is ApiResult.Success -> state.copy(runs = result.value, runsLoading = false, runsError = null)
                    else -> state.copy(
                        runsLoading = false,
                        runsError = result.errorMessage.takeIf { state.runs.isEmpty() },
                        sessionExpired = result == ApiResult.SessionExpired,
                    )
                }
            }
        }
    }

    /**
     * A finished run shows up as a changed session, and a job added, edited or removed anywhere (the
     * agent's cron tool, the CLI, Desktop) as `cron.changed`; refetch so the list and runs stay current.
     */
    @OptIn(FlowPreview::class)
    private fun observeServerChanges() {
        viewModelScope.launch {
            connection.events
                .filter { it.type == "sessions.changed" || it.type == "cron.changed" }
                .debounce(1_000)
                .collect { if (visible) refresh() }
        }
    }
}

/**
 * Only the cross-profile list tags a job with its profile; a job sent back from a create or an action
 * isn't, so it keeps the profile it's known to be in, or a routine would drop out of its bot's list.
 */
private fun ApiResult<CronJob>.withProfile(profile: String?): ApiResult<CronJob> =
    if (this is ApiResult.Success && value.profile == null && profile != null) ApiResult.Success(value.copy(profile = profile)) else this

private fun String?.orNone(): String? = this?.takeIf { it.isNotBlank() }

/**
 * The picker as a job's form shows it: the catalog's current model is the profile's chat default, but cron runs can
 * use another (`cron.model`), so with no model of its own the job has nothing marked.
 */
internal fun ModelPickerState.forJob(): ModelPickerState = copy(catalog = catalog?.copy(currentModel = null, currentProvider = null))
