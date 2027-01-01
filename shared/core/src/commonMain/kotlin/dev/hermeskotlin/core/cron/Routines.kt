package dev.hermeskotlin.core.cron

/**
 * Bot Mode's routines are plain cron jobs, named `[bot:<profile>] <title>` and kept in the bot's own
 * profile's cron store, so a run happens as that bot, with its keys, skills and memory (cron/jobs.py).
 * Desktop's Routines pane (apps/desktop/src/plugins/hermes-bots/cron.tsx) makes and reads them this way;
 * the CLI lists them with `hermes cron list`.
 */
object Routines {
    private val BOT_TAG = Regex("""^\[bot:([a-z0-9][a-z0-9_-]*)]\s*""", RegexOption.IGNORE_CASE)

    /**
     * Delivered into the owning bot's Bot Chat as a message it reads and answers (one turn per run), rather
     * than kept only as the run's own session. Bare, so the scheduler resolves it to the job's own profile.
     */
    const val BOT_CHAT_DELIVERY = "bot-chat"

    /** The name a routine of [profile] titled [title] is stored under. */
    fun name(profile: String, title: String): String = "[bot:$profile] ${title.trim()}"

    /** The bot a job's name tags it for, or null when it isn't tagged. */
    fun taggedBot(name: String): String? = BOT_TAG.find(name)?.groupValues?.get(1)?.lowercase()

    /** [name] without its `[bot:…]` tag. */
    fun title(name: String): String = name.replace(BOT_TAG, "")

    internal const val DEFAULT_PROFILE = "default"
}

/** The job's name without a `[bot:…]` tag; the name itself for any other job. */
val CronJob.routineTitle: String get() = Routines.title(name)

/**
 * Whether the job is [bot]'s routine: one in the bot's own cron store. Before profile-scoped stores,
 * Desktop kept every routine in the launch profile's store, tagged with the bot; those count too.
 */
fun CronJob.isRoutineOf(bot: String): Boolean {
    val owner = profile ?: Routines.DEFAULT_PROFILE
    val tagged = Routines.taggedBot(name)
    // The launch store also holds other bots' older routines, tagged for them: theirs, not the default's.
    if (owner == Routines.DEFAULT_PROFILE) return (tagged ?: Routines.DEFAULT_PROFILE) == bot.lowercase()
    return owner.equals(bot, ignoreCase = true)
}

/**
 * Whether the job is still [other], read at another time. An id alone doesn't say: a profile copied from another has its
 * jobs' ids too, and a routine in the launch profile's store can go to another bot by its tag. An older gateway doesn't
 * say whose store a job is in.
 */
fun CronJob.isSameAs(other: CronJob): Boolean {
    if (id != other.id) return false
    if (profile != null && other.profile != null && !profile.equals(other.profile, ignoreCase = true)) return false
    val store = profile ?: other.profile ?: Routines.DEFAULT_PROFILE
    return store != Routines.DEFAULT_PROFILE || Routines.taggedBot(name) == Routines.taggedBot(other.name)
}

/** Why a job isn't doing what it's set to do, in a line; null while it's fine. */
val CronJob.problem: String? get() {
    val previousRunProblem = runProblem
    // A pause can stop an already failing routine without recording another run.
    if (paused && (previousRunProblem != null || missedFire) && !pausedReason.isNullOrBlank()) return pausedReason.firstLine()
    return if (missedLastFire) {
        listOfNotNull("Missed its last scheduled run", lastFireError?.firstLine()).joinToString(": ")
    } else {
        previousRunProblem
    }
}

/**
 * The latest thing on record is a fire the runner never got: it leaves no run and no status, only a stamp
 * that a good run clears (a failed one doesn't). A stamp older than a failed run defers to that failure,
 * and a job that's paused, done or stopped isn't waiting on its fires.
 */
val CronJob.missedLastFire: Boolean get() {
    if (!missedFire || state in setOf("paused", "completed", "error")) return false
    if (runProblem == null) return true
    val at = missedFireEpochSeconds ?: return false
    return at > (lastRunEpochSeconds ?: return true)
}

private fun String.firstLine(): String = trim().lineSequence().first().take(160)

private val CronJob.runProblem: String? get() {
    val reason = listOf(lastDeliveryError, lastError, pausedReason).firstOrNull { !it.isNullOrBlank() }?.trim()
    val headline = when (lastStatus) {
        "error" -> "The last run failed"
        // The run worked, but its result never reached anyone: not a run to trust.
        "delivery_failed" -> "The last run's result wasn't delivered"
        "blocked_config" -> "Couldn't run: something isn't set up"
        else -> return when {
            state == "error" -> reason ?: "Stopped after an error"
            // An older store, or a run that died before writing its status, leaves only the error.
            lastStatus == null -> lastError?.takeIf { it.isNotBlank() }?.firstLine()
            else -> null
        }
    }
    return listOfNotNull(headline, reason?.firstLine()).joinToString(": ")
}
