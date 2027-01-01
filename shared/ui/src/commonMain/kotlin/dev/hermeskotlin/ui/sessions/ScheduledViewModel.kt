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
import dev.hermeskotlin.core.cron.isSameAs
import dev.hermeskotlin.core.cron.routineTitle
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.models.ModelOption
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.Rereads
import dev.hermeskotlin.ui.chat.ModelPickerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    /** That job as it was opened: whatever takes its id later is another ([isSameAs]). Null until its list is there. */
    val openedAs: CronJob? = null,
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
    val openJob: CronJob? get() = jobs.firstOrNull { if (openedAs != null) it.isSameAs(openedAs) else it.id == openJobId }
}

/** The job form's state outside its three text fields, which live on the view model. */
data class JobEditor(
    /** Null for a new job. */
    val jobId: String? = null,
    /** That job as the form opened on it: whatever takes its id later is another ([isSameAs]). */
    val job: CronJob? = null,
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

    /** What the page is of: a gateway's jobs, or with an owner one bot's routines there. */
    private data class Binding(val gateway: SavedGateway, val owner: RoutineOwner?)

    private val bound = MutableStateFlow<Binding?>(null)
    private val gateway: SavedGateway? get() = bound.value?.gateway

    /** The bot whose routines these are; null for every scheduled job. */
    private val owner: RoutineOwner? get() = bound.value?.owner

    /** The page is on screen ([setVisible]). */
    private val visible = MutableStateFlow(false)

    /** Every job, each with its whole prompt, comes in one answer. */
    private val jobReads = Rereads(connection, visible)
    /** The open job and its runs, a small answer that can follow each change. */
    private val openJobReads = Rereads(connection, visible, OPEN_JOB_EVERY_MS)

    /** Counts the changes made here, so a list asked for before one can't undo it on screen. */
    private var changesHere = 0

    /** Counts the reads that bring jobs, and which of them brought the list, so an older answer can't undo a newer. */
    private var jobsAsked = 0
    private var listAsked = 0

    /** What a job's own read brought since the list was last asked for: [job], or null when [of] is gone. */
    private class OwnRead(val asked: Int, val of: CronJob, val job: CronJob?)

    private val ownReads = mutableMapOf<String, OwnRead>()

    /** Counts the times the form opened or closed, so a save that outlives its form can tell. */
    private var editorGeneration = 0

    init {
        viewModelScope.launch {
            bound.collectLatest { of -> if (of != null) jobReads.follow { readJobs(of) } }
        }
        viewModelScope.launch {
            combine(bound, _state) { of, state -> of to state.openJobId }.distinctUntilChanged().collectLatest { (of, jobId) ->
                if (of != null && jobId != null) openJobReads.follow { readOpenJob(of, jobId) }
            }
        }
        observeServerChanges()
    }

    fun bind(gateway: SavedGateway, owner: RoutineOwner? = null) {
        val of = Binding(gateway, owner)
        if (bound.value == of) return
        editorGeneration++
        ownReads.clear()
        _state.value = ScheduledUiState()
        _modelPicker.value = ModelPickerState()
        modelsOf = null
        bound.value = of
    }

    /**
     * Whether the page shows. This view model outlives it, so out of sight nothing is read; coming into sight reads
     * what changed meanwhile.
     */
    fun setVisible(visible: Boolean) {
        if (visible && !this.visible.value) refresh()
        this.visible.value = visible
    }

    /** Refetches the jobs, and the open job's runs. */
    override fun refresh() {
        jobReads.now()
        openJobReads.now()
    }

    /** False when there was no answer, so it's asked again. */
    private suspend fun readJobs(of: Binding): Boolean {
        val changesBefore = changesHere
        val asked = ++jobsAsked
        val result = api.jobs(of.gateway.gatewayUrl)
        if (bound.value != of) return true
        if (changesHere != changesBefore) {
            jobReads.now()
            return true
        }
        if (result is ApiResult.Success) {
            listAsked = asked
            ownReads.values.removeAll { it.asked < asked }
        }
        _state.update { state ->
            when (result) {
                is ApiResult.Success -> {
                    val jobs = result.value.filter { of.owner == null || it.isRoutineOf(of.owner.profile) }.mapNotNull { job ->
                        val own = ownReads[job.id]?.takeIf { job.isSameAs(it.of) }
                        if (own == null) job else own.job
                    }
                    state.copy(
                        jobs = jobs,
                        openedAs = state.openedAs?.inStoreAsIn(jobs) ?: jobs.firstOrNull { it.id == state.openJobId },
                        editor = state.editor?.let { it.copy(job = it.job?.inStoreAsIn(jobs)) },
                        loading = false,
                        error = null,
                    )
                }
                else -> state.copy(
                    loading = false,
                    error = result.errorMessage.takeIf { state.jobs.isEmpty() },
                    sessionExpired = result == ApiResult.SessionExpired,
                )
            }
        }
        // An expired sign-in shows the sign-in screen; asking again wouldn't help.
        return result is ApiResult.Success || result == ApiResult.SessionExpired
    }

    override fun openJob(jobId: String) {
        _state.update { state ->
            state.copy(
                openJobId = jobId,
                openedAs = state.jobs.firstOrNull { it.id == jobId },
                confirmingDelete = false,
                runs = emptyList(),
                runsLoading = true,
                runsError = null,
            )
        }
        openJobReads.now()
    }

    override fun closeJob() {
        _state.update { it.copy(openJobId = null, openedAs = null, runs = emptyList(), runsLoading = false, runsError = null) }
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
            job = job,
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
        val profile = editor.job?.profile ?: owner?.profile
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
        val existing = editor.job?.let { job -> _state.value.jobs.firstOrNull { it.isSameAs(job) } }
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
                // Against what the form opened with: a field left alone isn't sent, or it would undo an edit made elsewhere since.
                val opened = editor.job ?: existing
                val changes = buildMap {
                    if (draft.name != opened.name) put("name", draft.name)
                    if (draft.prompt != opened.prompt.trim()) put("prompt", draft.prompt)
                    if (draft.schedule.isNotEmpty() && draft.schedule != opened.editableSchedule) put("schedule", draft.schedule)
                    if (draft.deliver != (opened.deliver ?: LOCAL_DELIVERY.id)) put("deliver", draft.deliver)
                    // All go together: a model kept with another provider's name would be looked up there, and a kept
                    // endpoint would still be called (v0.23.2+ refuse a provider that doesn't match it). Empty clears.
                    val existingBaseUrl = opened.baseUrl.orNone()
                    if (draft.model != opened.model.orNone() || draft.provider != opened.provider.orNone() || editor.baseUrl != existingBaseUrl) {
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
                        changesHere++
                        val saved = result.value
                        val jobs = when {
                            // One that went meanwhile, or whose id is another's by now, stays gone: a newer read said so.
                            existing != null -> state.jobs.map { if (it.isSameAs(existing)) saved else it }
                            state.jobs.any { it.id == saved.id } -> state.jobs
                            else -> listOf(saved) + state.jobs
                        }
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
                                openedAs = saved.inStoreAsIn(jobs),
                                runs = if (state.openJobId == saved.id) state.runs else emptyList(),
                                runsLoading = state.openJobId != saved.id || state.runsLoading,
                                message = message,
                            )
                        } else {
                            state.copy(jobs = jobs, openedAs = if (existing != null && state.openedAs?.isSameAs(existing) == true) saved else state.openedAs, message = message)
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
        }
    }

    override fun askDelete() = _state.update { it.copy(confirmingDelete = it.openJob != null) }

    override fun cancelDelete() = _state.update { it.copy(confirmingDelete = false) }

    override fun deleteJob() {
        val url = gateway?.gatewayUrl ?: return
        val owner = owner
        val job = _state.value.openJob
        _state.update { it.copy(confirmingDelete = false, busy = it.busy || job != null) }
        if (job == null) return
        viewModelScope.launch {
            val result = api.delete(url, job.id, job.profile)
            if (gateway?.gatewayUrl != url || this@ScheduledViewModel.owner != owner) return@launch
            if (result is ApiResult.Success) {
                changesHere++
                if (_state.value.openedAs?.isSameAs(job) == true) closeJob()
            }
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> state.copy(
                        busy = false,
                        jobs = state.jobs.filterNot { it.isSameAs(job) },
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
            if (gateway?.gatewayUrl != url) return@launch
            if (result is ApiResult.Success) changesHere++
            _state.update { state ->
                when (result) {
                    is ApiResult.Success -> state.copy(
                        busy = false,
                        jobs = state.jobs.replacing(result.value),
                        message = success?.let { said(it) },
                    )
                    else -> state.copy(
                        busy = false,
                        message = said(failure, detail = result.errorMessage),
                        sessionExpired = result == ApiResult.SessionExpired,
                    )
                }
            }
            if (result is ApiResult.Success) openJobReads.now()
        }
    }

    /**
     * Reads the open job's runs, and the job itself, whose last and next run they move. False when there was no
     * answer, so it's asked again.
     */
    private suspend fun readOpenJob(of: Binding, jobId: String): Boolean {
        val opened = _state.value.openedAs
        // Gone, and the runs under its id may be another's.
        if (opened != null && _state.value.openJob == null) return true
        val profile = opened?.profile
        val result = api.runs(of.gateway.gatewayUrl, jobId, profile = profile)
        if (bound.value != of || _state.value.openJobId != jobId || opened != null && _state.value.openJob == null) return true
        _state.update { state ->
            when (result) {
                is ApiResult.Success -> state.copy(runs = result.value, runsLoading = false, runsError = null)
                else -> state.copy(
                    runsLoading = false,
                    runsError = result.errorMessage.takeIf { state.runs.isEmpty() },
                    sessionExpired = result == ApiResult.SessionExpired,
                )
            }
        }
        if (result !is ApiResult.Success) return result == ApiResult.SessionExpired
        val known = _state.value.openJob ?: return true
        val changesBefore = changesHere
        val asked = ++jobsAsked
        val job = api.job(of.gateway.gatewayUrl, jobId, known.profile).withProfile(known.profile)
        // Without an answer the job is as the list has it, which is read again soon anyway; as it is with a newer list.
        if (job !is ApiResult.Success || bound.value != of || changesHere != changesBefore || listAsked > asked) return true
        // The id can be another's by now: the job went to another bot, or only a copy in another store is left.
        val own = OwnRead(asked, known, job.value.takeIf { it.isSameAs(known) })
        ownReads[jobId] = own
        _state.update { state -> state.copy(jobs = state.jobs.mapNotNull { if (it.isSameAs(known)) own.job else it }) }
        if (own.job == null) jobReads.now()
        return true
    }

    /**
     * A finished run shows up as a changed session, and a job added, edited or removed anywhere (the agent's cron
     * tool, the CLI, Desktop) as `cron.changed`, which the gateway only says of the profile it runs as. Both come
     * every few seconds from a busy gateway, mostly for nothing the page shows: only the open job follows them closely.
     */
    private fun observeServerChanges() {
        viewModelScope.launch {
            connection.events.filter { it.type == "cron.changed" || it.type == "sessions.changed" }.collect {
                jobReads.changed()
                openJobReads.changed()
            }
        }
    }

    private companion object {
        /** How often a run of changes is read for the open job. */
        const val OPEN_JOB_EVERY_MS = 5_000L
    }
}

/** The job with its store, when only the list [jobs] says which: a job just created comes back without. */
private fun CronJob.inStoreAsIn(jobs: List<CronJob>): CronJob =
    if (profile != null) this else copy(profile = jobs.firstOrNull { it.isSameAs(this) }?.profile)

/** The list with [job] in the place of what it had of it. */
private fun List<CronJob>.replacing(job: CronJob): List<CronJob> = map { if (it.isSameAs(job)) job else it }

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
