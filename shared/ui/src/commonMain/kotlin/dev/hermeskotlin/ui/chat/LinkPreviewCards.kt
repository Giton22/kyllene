package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.util.lerp
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Link
import com.composables.icons.lucide.Lucide
import dev.hermeskotlin.designsystem.components.plainTextClipEntry
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.sessions.RowContextMenu
import dev.hermeskotlin.ui.sessions.RowMenuItem
import dev.hermeskotlin.ui.sessions.onSecondaryPress
import kotlinx.coroutines.launch
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.media.LinkPreview
import dev.hermeskotlin.core.media.replyWebLinks
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

internal val LocalLinkPreviewLoader = staticCompositionLocalOf<suspend (String) -> LinkPreview?> { { null } }

// Keep enough to measure a recycled row immediately at its current width. Images stay in the loader.
internal class ReplyPreviews(val text: String, val urls: List<String>) {
    val cards = mutableMapOf<String, LinkPreview>()
}

/** Each card loads independently; its place stays in source order even when another site answers first. */
@Composable
internal fun LinkPreviewCards(
    text: String,
    messageKey: String,
    previews: MutableMap<String, ReplyPreviews>?,
    following: () -> Boolean,
    onFrame: (Int) -> Unit,
) {
    val saved = previews?.get(messageKey)
    val row by produceState(saved?.takeIf { it.text == text }, text) {
        if (value?.text == text) return@produceState
        val urls = withContext(Dispatchers.Default) { replyWebLinks(text) }
        val next = ReplyPreviews(text, urls)
        // A caption can grow while keeping its links. Carry those cards across even if a retry fails.
        val previous = value ?: saved
        for (url in urls) previous?.cards?.get(url)?.let { next.cards[url] = it }
        if (next.cards.isEmpty()) previews?.remove(messageKey) else previews?.set(messageKey, next)
        value = next
    }
    val current = row ?: return
    val load = LocalLinkPreviewLoader.current
    val anchor by rememberUpdatedState(onFrame)
    current.urls.forEach { url ->
        key(url) {
            var card by remember { mutableStateOf(current.cards[url]) }
            val restored = remember { card != null }
            LaunchedEffect(current, load) {
                val loaded = load(url) ?: return@LaunchedEffect
                if (current !== row) return@LaunchedEffect
                // Refresh only the thumbnail. A different title or description could resize a restored row.
                val details = current.cards.getOrPut(url) {
                    LinkPreview(url, loaded.title, loaded.description, null)
                }
                previews?.set(messageKey, current)
                if (card == null) anchor(0)
                card = LinkPreview(url, details.title, details.description, loaded.image)
            }
            card?.let {
                val fromBottom = remember { !following() }
                val motion = if (restored) Modifier else previewReveal(fromBottom, onFrame)
                LinkPreviewCard(it, motion)
            }
        }
    }
}

@Composable
private fun previewReveal(fromBottom: Boolean, onFrame: (Int) -> Unit): Modifier {
    var height by remember { mutableStateOf(0) }
    var previous by remember { mutableStateOf(0f) }
    val progress = revealProgress { fraction ->
        onFrame(lerp(0, height, fraction) - lerp(0, height, previous))
        previous = fraction
    } ?: return Modifier
    val reveal = replyReveal(0, progress, fromBottom = fromBottom)
    if (!fromBottom) return reveal
    // Never pull the reader down for a card opening outside the viewport.
    return reveal.onGloballyPositioned {
        height = if (it.boundsInWindow().height > 0f) it.size.height else 0
    }
}

@Composable
private fun LinkPreviewCard(card: LinkPreview, modifier: Modifier) {
    val uris = LocalUriHandler.current
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val bitmap = card.image?.let { rememberDecodedImage(it, maxEdge = 320).bitmap }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var menuOpen by remember { mutableStateOf(false) }
    val open = { runCatching { uris.openUri(card.url) }; Unit }
    val openLabel = stringResource(Res.string.chat_link_open)
    val copyLabel = stringResource(Res.string.chat_link_copy)
    // A right-click offers the link itself, as a browser's does.
    RowContextMenu(menuOpen, onDismiss = { menuOpen = false }) {
        listOf(
            RowMenuItem(openLabel, Lucide.ExternalLink, run = open),
            RowMenuItem(copyLabel, Lucide.Link) { scope.launch { clipboard.setClipEntry(plainTextClipEntry(card.url)) } },
        )
    }
    Row(
        modifier.fillMaxWidth().clip(shape).border(1.dp, Theme[colors][stroke], shape)
            .background(Theme[colors][surface])
            .then(if (isDesktop) Modifier.onSecondaryPress { menuOpen = true } else Modifier)
            .handCursor().clickable(onClick = open).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(80.dp).clip(shape)) {
            if (bitmap != null) Image(bitmap, contentDescription = null, modifier = Modifier.size(80.dp), contentScale = ContentScale.Crop)
            else UnstyledIcon(Lucide.Globe, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.padding(24.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(card.domain, style = Theme[typography][caption], color = Theme[colors][textSecondary], maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(card.title, style = Theme[typography][bodySmall], color = Theme[colors][text], maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (card.description.isNotBlank()) Text(card.description, style = Theme[typography][caption], color = Theme[colors][textSecondary], maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
