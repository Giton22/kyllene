package dev.hermeskotlin.ui.bots

import dev.hermeskotlin.designsystem.components.Tooltip
import dev.hermeskotlin.designsystem.components.handCursor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Blocks
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Cpu
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.SlidersHorizontal
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.bots.BOT_SWATCHES
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotDetails
import dev.hermeskotlin.core.bots.BotDraft
import dev.hermeskotlin.core.bots.BotMeta
import dev.hermeskotlin.core.bots.BotShape
import dev.hermeskotlin.core.bots.botIdentity
import dev.hermeskotlin.core.bots.botLook
import dev.hermeskotlin.core.bots.cssHex
import dev.hermeskotlin.core.bots.displayNameFor
import dev.hermeskotlin.core.models.displayModelName
import dev.hermeskotlin.core.models.displayProviderName
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.components.VerticalScrollbar
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutHandler
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.text
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.keysLabel
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.SubpageHeader
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.compose.resources.stringResource

/**
 * Making a bot or changing one, as a page over the app: its face (a picture, or a shape and colour), name,
 * role, what it's for, and optionally the persona it runs with. A new bot's name becomes its profile id; an
 * edit sends only what changed, so a change made on Desktop meanwhile isn't undone.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BotEditor(
    /** The bot to change, or null to make a new one. */
    bot: Bot?,
    /** Profile ids already in use. */
    taken: Set<String>,
    busy: Words?,
    loadDetails: suspend () -> BotDetails?,
    onBack: () -> Unit,
    onCreate: (BotDraft) -> Unit,
    /** [photo] is the picture to keep, [PhotoEdit.Unchanged] when it wasn't touched. */
    onSave: (description: String?, soul: String?, look: Map<String, JsonElement?>, photo: PhotoEdit) -> Unit,
    /** The bot as the roster has it now, for what's saved apart from the form (its model). */
    live: Bot? = bot,
    saveError: Words? = null,
    /** Picks the model the bot runs; saved on its own, at once. */
    onPickModel: () -> Unit = {},
    /** Opens the bot's skills, tools and connectors. */
    onCapabilities: () -> Unit = {},
    /** Opens the bot's own Hermes settings. */
    onConfig: () -> Unit = {},
    /** The bot's picture now, as the roster shows it; null when it wears its shape. */
    picture: ByteArray? = null,
    /** Whether desktop keyboard shortcuts (Ctrl+S) are active; disable while an overlay covers the editor. */
    keysEnabled: Boolean = true,
) {
    PlatformBackHandler(enabled = busy == null, onBack = onBack)
    val meta = bot?.meta ?: BotMeta()
    val name = rememberTextFieldState()
    val title = rememberTextFieldState(meta.title.orEmpty())
    val description = rememberTextFieldState()
    val soul = rememberTextFieldState()
    var details by remember { mutableStateOf<BotDetails?>(null) }
    // The look the bot has now, so picking what it already wears changes nothing.
    val current = remember(bot) { bot?.let(::botLook) }
    var shape by remember { mutableStateOf(current?.shape) }
    var color by remember { mutableStateOf(current?.color) }
    // A picture picked here, or taken away, kept apart from the shape until Save.
    var photo by remember { mutableStateOf<PhotoEdit>(PhotoEdit.Unchanged) }
    var photoProblem by remember { mutableStateOf<String?>(null) }
    val shownPicture = when (val edit = photo) {
        PhotoEdit.Unchanged -> picture
        PhotoEdit.Removed -> null
        is PhotoEdit.Picked -> edit.png
    }
    val pickPhoto = rememberBotPhotoPicker(
        onPicked = { photo = PhotoEdit.Picked(it); photoProblem = null },
        onError = { photoProblem = it },
    )
    var typedName by remember { mutableStateOf("") }
    var typedTitle by remember { mutableStateOf(meta.title.orEmpty()) }
    LaunchedEffect(name) { snapshotFlow { name.text.toString() }.collect { typedName = it } }
    LaunchedEffect(title) { snapshotFlow { title.text.toString() }.collect { typedTitle = it } }
    LaunchedEffect(bot) {
        if (bot == null) return@LaunchedEffect
        loadDetails()?.let { loaded ->
            details = loaded
            description.setTextAndPlaceCursorAtEnd(loaded.description)
            soul.setTextAndPlaceCursorAtEnd(loaded.soul)
        }
    }
    val (slug, autoTitle) = remember(typedName) { botIdentity(typedName, "") }
    val profile = bot?.name ?: slug
    val problem = if (bot == null && typedName.isNotBlank()) BotDraft(slug).problem(taken) else null
    val preview = remember(profile, shape, color) {
        Bot(
            name = profile.ifEmpty { "agent" },
            uiMeta = JsonObject(
                mapOf(
                    BotMeta.KEY to JsonObject(
                        buildMap {
                            shape?.let { put("shape", JsonPrimitive(it.name.lowercase())) }
                            color?.let { put("color", JsonPrimitive(cssHex(it))) }
                            put("custom", JsonPrimitive(shape != null || color != null))
                        },
                    ),
                ),
            ),
        )
    }

    val canSubmit = if (bot == null) busy == null && typedName.isNotBlank() && problem == null else busy == null
    val submit: () -> Unit = {
        if (bot == null) {
            onCreate(
                BotDraft(
                    profile = slug,
                    title = title.text.toString().trim().ifEmpty { autoTitle },
                    description = description.text.toString().trim(),
                    shape = shape,
                    color = color?.let(::cssHex),
                    soul = soul.text.toString().trim(),
                ),
            )
        } else {
            val look = buildMap<String, JsonElement?> {
                val newTitle = title.text.toString().trim()
                if (newTitle != meta.title.orEmpty()) put("title", JsonPrimitive(newTitle))
                if (shape != current?.shape) shape?.let { put("shape", JsonPrimitive(it.name.lowercase())) }
                if (color != current?.color) color?.let { put("color", JsonPrimitive(cssHex(it))) }
                // Desktop reads imageKind to know whether to draw the picture or the shape.
                val kind = when {
                    photo is PhotoEdit.Picked -> "photo"
                    photo == PhotoEdit.Removed || shape != current?.shape || color != current?.color -> "shape"
                    else -> null
                }
                kind?.let {
                    put("custom", JsonPrimitive(true))
                    put("imageKind", JsonPrimitive(it))
                }
            }
            val loaded = details
            onSave(
                description.text.toString().trim().takeIf { loaded != null && it != loaded.description.trim() },
                soul.text.toString().trim().takeIf { loaded != null && it.isNotEmpty() && it != loaded.soul.trim() },
                look,
                photo,
            )
        }
    }
    ShortcutHandler(enabled = keysEnabled && canSubmit) { (it == Shortcut.Save).also { save -> if (save) submit() } }

    val scroll = rememberScrollState()
    val desktopLayout = LocalDesktopLayout.current
    val previewTitle = botPreviewTitle(
        bot = bot,
        slug = slug,
        autoTitle = autoTitle,
        typedTitle = typedTitle,
        emptyFallback = stringResource(Res.string.bots_new_bot),
    )
    val actionLabel = stringResource(if (bot == null) Res.string.bots_make else Res.string.bots_save)
    val statusNote = busy?.text() ?: saveError?.text() ?: if (bot != null && details == null) {
        stringResource(Res.string.bots_reading_details, bot.label)
    } else {
        null
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Theme[colors][background]).windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // Keep the action bar pinned unless a very short viewport (such as phone landscape with the IME up)
        // needs the full height for the form fields.
        val pinFooter = maxHeight >= 340.dp
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                SubpageHeader(
                    if (bot == null) stringResource(Res.string.bots_new_bot) else stringResource(Res.string.bots_edit_named, bot.label),
                    onBack = { if (busy == null) onBack() },
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxWidth()
                        .verticalScroll(scroll)
                        .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    val cardShape = RoundedCornerShape(Theme[radii][radiusLarge])
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(Theme[colors][surface])
                            .border(1.dp, Theme[colors][stroke], cardShape),
                    ) {
                        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                            // Keep title and @handle roomy across locales: only place photo buttons inline when
                            // there is enough width for the avatar, readable identity text, and the visible actions.
                            val inlinePhotoButtons = maxWidth >= if (shownPicture != null) 500.dp else 400.dp
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    BotAvatar(preview, picture = shownPicture, size = 56.dp)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            previewTitle,
                                            style = Theme[typography][body].copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                                            color = Theme[colors][text],
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (profile.isNotEmpty()) {
                                            Text(
                                                "@$profile",
                                                style = Theme[typography][code].copy(fontSize = 12.sp),
                                                color = Theme[colors][textTertiary],
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    // A picture is saved with the bot, so a new one gets it once it's made.
                                    if (bot != null && inlinePhotoButtons) {
                                        PhotoButtons(
                                            hasPhoto = shownPicture != null,
                                            enabled = busy == null,
                                            onPick = pickPhoto,
                                            onRemove = { photo = if (picture == null) PhotoEdit.Unchanged else PhotoEdit.Removed },
                                        )
                                    }
                                }
                                if (bot != null && !inlinePhotoButtons) {
                                    PhotoButtons(
                                        hasPhoto = shownPicture != null,
                                        enabled = busy == null,
                                        onPick = pickPhoto,
                                        onRemove = { photo = if (picture == null) PhotoEdit.Unchanged else PhotoEdit.Removed },
                                    )
                                }
                                photoProblem?.let { Text(it, style = Theme[typography][caption], color = Theme[colors][danger]) }
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                        val minTarget = MinTouchTarget
                        val tileGap = if (desktopLayout) 6.dp else 4.dp
                        BoxWithConstraints(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = if (desktopLayout) 14.dp else 10.dp, vertical = 12.dp)
                                .alpha(if (shownPicture != null) 0.55f else 1f),
                        ) {
                            val shapeCols = if (maxWidth >= minTarget * BotShape.entries.size + tileGap * (BotShape.entries.size - 1)) {
                                BotShape.entries.size
                            } else {
                                4
                            }
                            val shapeHeight = if (desktopLayout) 42.dp else minTarget
                            val shapeAvatarSize = if (desktopLayout) 26.dp else 24.dp
                            val swatchCols = when {
                                maxWidth >= minTarget * BOT_SWATCHES.size + tileGap * (BOT_SWATCHES.size - 1) -> BOT_SWATCHES.size
                                maxWidth >= minTarget * 6 + tileGap * 5 -> 6
                                else -> 4
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(tileGap)) {
                                    BotShape.entries.chunked(shapeCols).forEach { row ->
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(tileGap),
                                        ) {
                                            row.forEach { option ->
                                                val look = Bot(
                                                    name = profile.ifEmpty { "agent" },
                                                    uiMeta = JsonObject(
                                                        mapOf(
                                                            BotMeta.KEY to JsonObject(
                                                                mapOf(
                                                                    "shape" to JsonPrimitive(option.name.lowercase()),
                                                                    "custom" to JsonPrimitive(true),
                                                                ) + (color?.let { mapOf("color" to JsonPrimitive(cssHex(it))) } ?: emptyMap()),
                                                            ),
                                                        ),
                                                    ),
                                                )
                                                Choice(
                                                    selected = shownPicture == null && option == (shape ?: botLook(preview).shape),
                                                    label = shapeName(option),
                                                    onClick = {
                                                        shape = option
                                                        if (shownPicture != null) photo = if (picture == null) PhotoEdit.Unchanged else PhotoEdit.Removed
                                                    },
                                                    modifier = Modifier.weight(1f).height(shapeHeight),
                                                ) {
                                                    BotAvatar(look, picture = null, size = shapeAvatarSize)
                                                }
                                            }
                                            repeat(shapeCols - row.size) { Spacer(Modifier.weight(1f)) }
                                        }
                                    }
                                }
                                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(tileGap)) {
                                    BOT_SWATCHES.chunked(swatchCols).forEach { row ->
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(tileGap),
                                        ) {
                                            row.forEach { swatch ->
                                                Choice(
                                                    selected = shownPicture == null && color == swatch,
                                                    label = cssHex(swatch),
                                                    onClick = {
                                                        color = swatch
                                                        if (shownPicture != null) photo = if (picture == null) PhotoEdit.Unchanged else PhotoEdit.Removed
                                                    },
                                                    modifier = Modifier.weight(1f).height(minTarget),
                                                ) {
                                                    Box(Modifier.size(20.dp).background(Color(0xFF000000 or swatch.toLong()), CircleShape))
                                                }
                                            }
                                            repeat(swatchCols - row.size) { Spacer(Modifier.weight(1f)) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (bot == null) {
                        // With a keyboard, a new bot's page opens ready for its name to be typed.
                        val nameFocus = remember { FocusRequester() }
                        if (isDesktop) LaunchedEffect(Unit) { nameFocus.requestFocus() }
                        TextField(
                            name,
                            focusRequester = nameFocus,
                            label = stringResource(Res.string.bots_name),
                            placeholder = stringResource(Res.string.bots_name_example),
                            supportingText = when {
                                typedName.isBlank() -> stringResource(Res.string.bots_name_detail)
                                problem == null -> stringResource(Res.string.bots_profile_named, slug)
                                else -> null
                            },
                            error = problem,
                        )
                    }
                    val titleExample = stringResource(Res.string.bots_title_example)
                    TextField(title, label = stringResource(Res.string.bots_title), placeholder = autoTitle.ifEmpty { titleExample })
                    TextField(
                        description,
                        label = stringResource(Res.string.bots_description),
                        enabled = bot == null || details != null,
                        placeholder = stringResource(Res.string.bots_description_placeholder),
                        singleLine = false,
                        maxLines = 5,
                    )
                    TextField(
                        soul,
                        label = stringResource(Res.string.bots_persona),
                        enabled = bot == null || details != null,
                        placeholder = if (bot == null) stringResource(Res.string.bots_persona_placeholder) else null,
                        supportingText = stringResource(Res.string.bots_persona_detail),
                        singleLine = false,
                        maxLines = 12,
                    )
                    // What it runs and can do: each saved as soon as it's picked, apart from the form.
                    if (bot != null) {
                        val now = live ?: bot
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionLabel(stringResource(Res.string.bots_how_it_works))
                            // The settings on one ringed card, split by hairlines.
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(cardShape)
                                    .background(Theme[colors][surface])
                                    .border(1.dp, Theme[colors][stroke], cardShape),
                            ) {
                                SettingRow(
                                    Lucide.Cpu,
                                    stringResource(Res.string.bots_model),
                                    now.model?.takeIf { it.isNotBlank() }?.let { model ->
                                        listOfNotNull(displayModelName(model), now.provider?.takeIf { it.isNotBlank() }?.let { displayProviderName(it) })
                                            .joinToString(" · ")
                                    } ?: stringResource(Res.string.bots_model_default),
                                    onClick = onPickModel,
                                )
                                Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                                SettingRow(
                                    Lucide.Blocks,
                                    stringResource(Res.string.bots_capabilities),
                                    stringResource(Res.string.bots_capabilities_detail, bot.label),
                                    onClick = onCapabilities,
                                )
                                Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                                SettingRow(
                                    Lucide.SlidersHorizontal,
                                    stringResource(Res.string.bots_config),
                                    stringResource(Res.string.bots_config_detail, bot.label),
                                    onClick = onConfig,
                                )
                            }
                        }
                    }
                    if (!pinFooter) {
                        ActionFooter(
                            desktopLayout = desktopLayout,
                            actionLabel = actionLabel,
                            statusNote = statusNote,
                            canSubmit = canSubmit,
                            busy = busy != null,
                            onBack = onBack,
                            onSubmit = submit,
                            pinned = false,
                        )
                    }
                }
                // The desktop's scrollbar, at the window's edge and bounded to the scrollable form.
                VerticalScrollbar(scroll, Modifier.align(Alignment.TopEnd).fillMaxHeight().padding(vertical = 2.dp, horizontal = 1.dp))
            }
            if (pinFooter) {
                // Anchored action bar so Save / Make bot stays within one tap regardless of scroll position.
                ActionFooter(
                    desktopLayout = desktopLayout,
                    actionLabel = actionLabel,
                    statusNote = statusNote,
                    canSubmit = canSubmit,
                    busy = busy != null,
                    onBack = onBack,
                    onSubmit = submit,
                    pinned = true,
                    modifier = Modifier.widthIn(max = 640.dp),
                )
            }
        }
    }
}

/** The live name shown in the Appearance card header as the user types a new bot's name or edits its title. */
internal fun botPreviewTitle(
    bot: Bot?,
    slug: String,
    autoTitle: String,
    typedTitle: String,
    emptyFallback: String,
): String = typedTitle.trim().ifEmpty {
    autoTitle.ifEmpty {
        when {
            bot != null -> bot.displayName?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (bot.name.equals(Bot.DEFAULT, ignoreCase = true)) "Hermes" else displayNameFor(bot.name, "")
            slug.isNotEmpty() -> displayNameFor(slug, "")
            else -> emptyFallback
        }
    }
}

@Composable
private fun ActionFooter(
    desktopLayout: Boolean,
    actionLabel: String,
    statusNote: String?,
    canSubmit: Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    onSubmit: () -> Unit,
    pinned: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .background(Theme[colors][background]),
    ) {
        if (pinned) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
        }
        val horizontalPadding = if (pinned) 16.dp else 0.dp
        val verticalPadding = if (pinned) 12.dp else 4.dp
        if (desktopLayout) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = verticalPadding),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (statusNote != null) {
                    Text(
                        statusNote,
                        style = Theme[typography][caption],
                        color = Theme[colors][textTertiary],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Button(
                    stringResource(Res.string.common_cancel),
                    onClick = onBack,
                    variant = ButtonVariant.Ghost,
                    enabled = !busy,
                )
                Tooltip(keysLabel("Ctrl+S")) {
                    Button(
                        actionLabel,
                        onClick = onSubmit,
                        leadingIcon = Lucide.Check,
                        enabled = canSubmit,
                        loading = busy,
                        modifier = Modifier.widthIn(min = 120.dp),
                    )
                }
            }
        } else {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = verticalPadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (statusNote != null) {
                    Text(
                        statusNote,
                        style = Theme[typography][caption],
                        color = Theme[colors][textTertiary],
                    )
                }
                Button(
                    actionLabel,
                    onClick = onSubmit,
                    leadingIcon = Lucide.Check,
                    enabled = canSubmit,
                    loading = busy,
                    size = ButtonSize.Large,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PhotoButtons(
    hasPhoto: Boolean,
    enabled: Boolean,
    onPick: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Button(
            stringResource(if (hasPhoto) Res.string.bots_photo_change else Res.string.bots_photo_choose),
            onClick = onPick,
            enabled = enabled,
            variant = ButtonVariant.Secondary,
            size = ButtonSize.Small,
        )
        if (hasPhoto) {
            Button(
                stringResource(Res.string.bots_photo_remove),
                onClick = onRemove,
                enabled = enabled,
                variant = ButtonVariant.Ghost,
                size = ButtonSize.Small,
            )
        }
    }
}

/** A face's shape, as its tooltip names it. */
@Composable
private fun shapeName(shape: BotShape): String = stringResource(
    when (shape) {
        BotShape.Circle -> Res.string.bots_shape_circle
        BotShape.Squircle -> Res.string.bots_shape_squircle
        BotShape.Pill -> Res.string.bots_shape_pill
        BotShape.Triangle -> Res.string.bots_shape_triangle
        BotShape.Hexagon -> Res.string.bots_shape_hexagon
        BotShape.Cloud -> Res.string.bots_shape_cloud
        BotShape.Drop -> Res.string.bots_shape_drop
    },
)

/** A row that opens one of the bot's settings: what it is, and what it's set to now. */
@Composable
private fun SettingRow(icon: ImageVector, title: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .handCursor()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(34.dp).background(Theme[colors][surface2], RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            UnstyledIcon(icon, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Theme[typography][body].copy(fontWeight = FontWeight.Medium), color = Theme[colors][text])
            Text(value, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary], maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        UnstyledIcon(Lucide.ChevronRight, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(16.dp))
    }
}

/** A face or color tile: picked, it sits on the accent tint with an accent edge, as the job editor's choices do. */
@Composable
private fun Choice(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    // Its name, for a pointer that rests on it.
    Tooltip(label, modifier) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(shape)
                .background(if (selected) Theme[colors][accentSoft] else Theme[colors][surface2], shape)
                .border(if (selected) 1.5.dp else 1.dp, if (selected) Theme[colors][accentText] else Theme[colors][stroke], shape)
                .handCursor()
                .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) { content() }
    }
}

/** What the editor does to a bot's picture on Save. */
sealed interface PhotoEdit {
    /** Left as it is: nothing is sent. */
    data object Unchanged : PhotoEdit

    /** Taken away: the bot wears its shape again. */
    data object Removed : PhotoEdit

    /** A new picture, a square PNG ready for the gateway. */
    class Picked(val png: ByteArray) : PhotoEdit
}
