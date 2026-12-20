package dev.hermeskotlin.desktop

import dev.hermeskotlin.core.chat.GeneratedImage
import dev.hermeskotlin.core.chat.extractReplyMedia
import dev.hermeskotlin.core.chat.replyTextOrNull
import dev.hermeskotlin.core.inbox.InboxRun
import dev.hermeskotlin.core.push.PushMessage
import dev.hermeskotlin.desktop.resources.*
import org.jetbrains.compose.resources.getString

internal sealed interface PushDestination {
    data class Bot(val name: String, val label: String, val session: String) : PushDestination
    data class Inbox(val key: String) : PushDestination
}

internal data class PushNotice(val notice: DesktopNotice, val profile: String?, val destination: PushDestination?)

/** Maps authenticated news only. Phone tools, incoming calls and remote content fetches are outside this receiver. */
internal suspend fun desktopPushNotice(
    message: PushMessage,
    current: () -> Boolean,
    jobTitle: String? = null,
    foreground: Boolean = false,
    notifyReplies: Boolean = true,
    hiddenBots: Set<String>? = emptySet(),
): PushNotice? {
    if (!current()) return null
    return when (message.type) {
        PushMessage.BOT_MESSAGE -> {
            val bot = message.bot?.takeIf { PROFILE.matches(it) } ?: return null
            if (foreground || !notifyReplies || hiddenBots == null || bot in hiddenBots) return null
            val session = message.session?.takeIf { SESSION.matches(it) } ?: return null
            val label = cleanLabel(message.label).ifBlank { bot }
            val reply = desktopReplyBody(message.text)
            PushNotice(DesktopNotice(label, reply ?: getString(Res.string.notice_reply_in), session, label, replyPreview = desktopReplyPreview(message.text)),
                bot.takeUnless { it == "default" }, PushDestination.Bot(bot, label, session))
        }
        PushMessage.CRON_RUN -> {
            val run = InboxRun.from(message) ?: return null
            if (foreground || !message.notify) return null
            val title = cleanLabel(jobTitle ?: run.title).ifBlank { getString(Res.string.notice_scheduled_job) }
            PushNotice(DesktopNotice(title, preview(run.text, getString(if (run.failed) Res.string.notice_run_failed else Res.string.notice_run_finished)),
                run.key, title), run.bot.takeUnless { it == "default" }, PushDestination.Inbox(run.key))
        }
        PushMessage.PING -> PushNotice(DesktopNotice("Kyllene", getString(Res.string.notice_push_working), null, null), null, null)
        else -> null
    }?.takeIf { current() }
}

private fun cleanLabel(value: String?): String = value.orEmpty().filterNot { it.isISOControl() }.trim().take(64)
private fun preview(value: String?, fallback: String): String = desktopReplyPreview(value) ?: fallback

// Text-only push lacks tool metadata. Drop the whole cache token, including its root and wrappers.
private val GENERATED_IMAGE_ECHO = Regex("""(?Um)(?:^|(?<!\h)\h++)\S*/\.hermes/cache/generated/images/\S*""")
private val MARKDOWN_LINK = Regex("!?\\[([^]]*)]\\([^)]*\\)")
private val QUOTE_PREFIX = Regex("""^(?: {0,3}> ?)++""")
private val CODE_INDENT = Regex("""^(?: {4}| {0,3}\t)""")
private val CODE_SPAN = Regex("""(`++)[^\n]*?\1""")
private val POSSIBLE_PATH = Regex("""(?<!\d)/|/(?!\d)|\\""")
private val THEMATIC_BREAK = Regex("""([-*_])(?:[ \t]*\1){2,}+""")
private val SIGN_OFF = Regex("""(?i)(thanks|thank you|cheers|best|regards|best regards)[!.,]?|[—–]\s+.+|sent from .+""")

/** Use the last prose paragraph only when the visible reply outgrows a notification. */
internal fun desktopReplyBody(value: String?, generated: List<GeneratedImage> = emptyList()): String? {
    val visible = extractReplyMedia(value.orEmpty(), generated).first
    val text = visible.replace(GENERATED_IMAGE_ECHO, "").trim()
    val first = desktopReplyPreview(text)?.replyTextOrNull()?.dropLastWhile { it.isHighSurrogate() } ?: return null
    if (text.length <= BODY_LIMIT) return first
    var fence: String? = null
    var atStart = false
    var outcome = first
    for (raw in text.lineSequence()) {
        // Keep code indentation at every quote depth. Only fence matching ignores it.
        val content = raw.replaceFirst(QUOTE_PREFIX, "")
        val line = content.trim()
        if (fence != null) {
            if (line.startsWith(fence) && line.all { it == line.first() }) fence = null
        } else if (line.startsWith("```") || line.startsWith("~~~")) {
            fence = line.takeWhile { it == line.first() }
            atStart = true
        } else if (line.isNotEmpty() && CODE_INDENT.containsMatchIn(content)) {
            atStart = false
        } else if ("```" in line || "~~~" in line || "<!--" in line || THEMATIC_BREAK.matches(line) ||
            (line.startsWith("[") && "]:" in line)
        ) {
            break
        } else if (line.isEmpty()) {
            atStart = true
        } else if (atStart) {
            atStart = false
            // Require words outside code and file references. A split span has no safe first line.
            val prose = line.replace(CODE_SPAN, " ").replace(MARKDOWN_LINK, " ").trim()
            if ('`' in prose || prose.startsWith('/') || prose.startsWith('\\')) continue
            if (prose.split(' ', '\t').none { word -> word.any { it.isLetterOrDigit() } && !POSSIBLE_PATH.containsMatchIn(word) }) continue
            val words = line.filterNot { it.isISOControl() }.replyTextOrNull() ?: continue
            if (!SIGN_OFF.matches(words)) {
                outcome = words.take(BODY_LIMIT).dropLastWhile { it.isHighSurrogate() }
            }
        }
    }
    return if (fence == null) outcome else first
}

// Keep pairing on the opening because a push can omit the end of the live reply.
internal fun desktopReplyPreview(value: String?): String? = value.orEmpty().lineSequence()
    .map { line -> line.filterNot { it.isISOControl() }.trim() }.firstOrNull { it.isNotEmpty() }?.take(BODY_LIMIT)
private val PROFILE = Regex("^[A-Za-z0-9_.-]{1,64}$")
private val SESSION = Regex("^[A-Za-z0-9_.:-]{1,128}$")
