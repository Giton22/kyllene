package dev.hermeskotlin.ui.chat

import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.compose.ui.tooling.preview.rememberA2uiPreviewSurface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.SquareTerminal
import com.composeunstyled.UnstyledButton
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesignWords
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.CodeSpan
import dev.hermeskotlin.designsystem.components.CodeToken
import dev.hermeskotlin.designsystem.components.SyntaxColors
import dev.hermeskotlin.designsystem.components.highlightedCode
import dev.hermeskotlin.designsystem.components.plainTextClipEntry
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.radiusXSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.well
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Custom Kyllene A2UI components registered alongside the Basic Catalog v1 components. */
internal val kylleneCustomA2uiComponents: List<A2uiComponent> = listOf(
    ScreenCodeBlock,
    ScreenDiffCard,
    ScreenQuickApproval,
)

/** Bordered syntax-highlighted code block with optional title or file name, language badge, and local copy pill. */
internal object ScreenCodeBlock : A2uiComponent {
    val CodeProperty = A2uiProperty.dynamicString("code", required = true, description = "Source code or command text to display.")
    val LanguageProperty = A2uiProperty.dynamicString("language", description = "Optional language label shown in the header.")
    val TitleProperty = A2uiProperty.dynamicString("title", description = "Optional title shown in the header.")
    val FilenameProperty = A2uiProperty.dynamicString("filename", description = "Optional file name shown when title is omitted.")

    override val name: String = "CodeBlock"
    override val description: String = "Displays a monospace code snippet with optional title, language badge, and copy action."
    override val properties: List<A2uiProperty<*>> =
        listOf(A2uiBasicCatalogV1.WeightProperty, CodeProperty, LanguageProperty, TitleProperty, FilenameProperty)

    @Composable
    override fun A2uiComponentScope.isReady(properties: A2uiComponentProperties): Boolean = properties.bind(CodeProperty) != null

    @Composable
    override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        val rawCode = properties.bind(CodeProperty) ?: return
        val language = properties.bind(LanguageProperty)?.trim()?.takeIf { it.isNotEmpty() }
        val heading = properties.bind(TitleProperty)?.trim()?.takeIf { it.isNotEmpty() }
            ?: properties.bind(FilenameProperty)?.trim()?.takeIf { it.isNotEmpty() }
        val shown = remember(rawCode) { normalizeCodeLines(rawCode) }
        val syntaxProfile = remember(language, heading) { resolveCodeSyntaxProfile(language, heading) }
        val highlighted = rememberHighlightedCodeText(shown, syntaxProfile)
        val shape = RoundedCornerShape(Theme[radii][radiusMedium])

        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(modifier.fillMaxWidth().clip(shape).background(Theme[colors][well]).border(1.dp, Theme[colors][stroke], shape)) {
                DisableSelection {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(Theme[colors][surface2])
                            .padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        UnstyledIcon(Lucide.SquareTerminal, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(13.dp))
                        Text(
                            text = heading ?: language ?: DEFAULT_CODE_LABEL,
                            style = Theme[typography][caption].copy(fontWeight = if (heading != null) FontWeight.Medium else FontWeight.Normal),
                            color = if (heading != null) Theme[colors][text] else Theme[colors][textTertiary],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (heading != null && language != null) {
                            val badgeShape = RoundedCornerShape(Theme[radii][radiusXSmall])
                            Text(
                                text = language,
                                style = Theme[typography][caption],
                                color = Theme[colors][textSecondary],
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .widthIn(max = MAX_LANGUAGE_BADGE_WIDTH)
                                    .clip(badgeShape)
                                    .background(Theme[colors][surface3])
                                    .border(1.dp, Theme[colors][stroke], badgeShape)
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                        CodeCopyPill(text = shown, enabled = LocalAgentScreenAllowsInput.current)
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                SelectionContainer {
                    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 12.dp)) {
                        BasicText(
                            text = highlighted,
                            style = Theme[typography][code].copy(color = Theme[colors][text], textDirection = TextDirection.Ltr),
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

internal fun normalizeCodeLines(raw: String): String =
    raw.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')

internal enum class CodeSyntaxProfile(
    val keywords: Set<String>,
    val hashComments: Boolean = false,
    val slashComments: Boolean = true,
    val dashComments: Boolean = false,
    val singleQuoteStrings: Boolean = true,
    val backtickStrings: Boolean = false,
    val annotations: Boolean = false,
) {
    Kotlin(
        keywords = setOf(
            "fun", "val", "var", "class", "object", "interface", "enum", "sealed", "data", "override",
            "private", "internal", "public", "protected", "return", "if", "else", "when", "for", "while",
            "do", "try", "catch", "finally", "throw", "import", "package", "suspend", "inline", "companion",
            "true", "false", "null", "is", "in", "as", "this", "super", "by", "init", "constructor",
        ),
        annotations = true,
    ),
    Python(
        keywords = setOf(
            "def", "class", "return", "if", "elif", "else", "for", "while", "try", "except", "finally",
            "with", "as", "import", "from", "pass", "break", "continue", "lambda", "yield", "async", "await",
            "in", "is", "not", "and", "or", "True", "False", "None", "raise", "assert",
        ),
        hashComments = true,
        slashComments = false,
        annotations = true,
    ),
    JavaScript(
        keywords = setOf(
            "function", "const", "let", "var", "class", "extends", "return", "if", "else", "switch", "case",
            "default", "for", "while", "do", "try", "catch", "finally", "throw", "import", "export", "from",
            "async", "await", "new", "typeof", "instanceof", "interface", "type", "enum", "implements",
            "true", "false", "null", "undefined", "this", "super",
        ),
        backtickStrings = true,
        annotations = true,
    ),
    Shell(
        keywords = setOf(
            "if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while", "case", "esac",
            "function", "export", "local", "readonly", "return", "exit", "set", "unset", "true", "false",
        ),
        hashComments = true,
        slashComments = false,
        backtickStrings = true,
    ),
    Systems(
        keywords = setOf(
            "fn", "let", "mut", "pub", "struct", "enum", "impl", "trait", "match", "use", "mod", "crate",
            "func", "package", "import", "type", "interface", "defer", "go", "chan", "select", "range",
            "int", "void", "char", "bool", "const", "static", "extern", "typedef", "sizeof", "namespace",
            "return", "if", "else", "for", "while", "switch", "case", "break", "continue", "true", "false", "null", "nil",
        ),
    ),
    Sql(
        keywords = setOf(
            "select", "from", "where", "join", "left", "right", "inner", "outer", "on", "group", "by",
            "order", "limit", "insert", "into", "values", "update", "set", "delete", "create", "table",
            "alter", "drop", "as", "and", "or", "not", "null", "in", "is", "distinct", "having", "union",
        ),
        slashComments = false,
        dashComments = true,
    ),
    Data(
        keywords = setOf("true", "false", "null", "yes", "no"),
        hashComments = true,
        slashComments = true,
    ),
}

internal fun resolveCodeSyntaxProfile(language: String?, heading: String?): CodeSyntaxProfile? {
    profileForToken(language)?.let { return it }
    val ext = heading?.takeIf { '.' in it }?.substringAfterLast('.')?.trim()?.takeIf { it.isNotEmpty() }
    return profileForToken(ext)
}

private fun profileForToken(token: String?): CodeSyntaxProfile? = when (token?.trim()?.lowercase()) {
    "kotlin", "kt", "kts", "java", "gradle", "groovy", "scala", "swift", "dart" -> CodeSyntaxProfile.Kotlin
    "python", "py", "python3", "ruby", "rb" -> CodeSyntaxProfile.Python
    "javascript", "js", "jsx", "mjs", "typescript", "ts", "tsx", "node" -> CodeSyntaxProfile.JavaScript
    "sh", "bash", "zsh", "shell", "fish", "console", "shell-session", "powershell", "ps1" -> CodeSyntaxProfile.Shell
    "rust", "rs", "go", "golang", "c", "h", "cpp", "c++", "cc", "hpp", "cs", "c#", "csharp", "zig" -> CodeSyntaxProfile.Systems
    "sql" -> CodeSyntaxProfile.Sql
    "json", "jsonc", "yaml", "yml", "toml", "ini", "xml", "html", "css", "scss" -> CodeSyntaxProfile.Data
    else -> null
}

internal fun tokenizeCode(code: String, profile: CodeSyntaxProfile): List<CodeSpan> {
    if (code.isEmpty()) return emptyList()
    val spans = ArrayList<CodeSpan>()
    val n = code.length
    var i = 0
    while (i < n) {
        val c = code[i]
        when {
            profile.slashComments && c == '/' && i + 1 < n && code[i + 1] == '/' -> {
                val start = i
                i += 2
                while (i < n && code[i] != '\n') i++
                spans += CodeSpan(start, i, CodeToken.Comment)
            }
            profile.slashComments && c == '/' && i + 1 < n && code[i + 1] == '*' -> {
                val start = i
                i += 2
                while (i + 1 < n && !(code[i] == '*' && code[i + 1] == '/')) i++
                i = if (i + 1 < n) i + 2 else n
                spans += CodeSpan(start, i, CodeToken.Comment)
            }
            profile.hashComments && c == '#' -> {
                val start = i
                i++
                while (i < n && code[i] != '\n') i++
                spans += CodeSpan(start, i, CodeToken.Comment)
            }
            profile.dashComments && c == '-' && i + 1 < n && code[i + 1] == '-' -> {
                val start = i
                i += 2
                while (i < n && code[i] != '\n') i++
                spans += CodeSpan(start, i, CodeToken.Comment)
            }
            c == '"' || (profile.singleQuoteStrings && c == '\'') || (profile.backtickStrings && c == '`') -> {
                val quote = c
                val start = i
                i++
                while (i < n) {
                    val ch = code[i]
                    if (ch == '\\' && i + 1 < n) {
                        i += 2
                    } else if (ch == quote) {
                        i++
                        break
                    } else if (ch == '\n' && quote != '`') {
                        break
                    } else {
                        i++
                    }
                }
                spans += CodeSpan(start, i, CodeToken.Text)
            }
            profile.annotations && c == '@' && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '_') -> {
                val start = i
                i += 2
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                spans += CodeSpan(start, i, CodeToken.Annotation)
            }
            c.isDigit() -> {
                val start = i
                i++
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_' || code[i] == '.')) i++
                spans += CodeSpan(start, i, CodeToken.Literal)
            }
            c.isLetter() || c == '_' -> {
                val start = i
                i++
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                val word = code.substring(start, i)
                val matches = if (profile == CodeSyntaxProfile.Sql) word.lowercase() in profile.keywords else word in profile.keywords
                if (matches) spans += CodeSpan(start, i, CodeToken.Keyword)
            }
            else -> i++
        }
    }
    return spans
}

@Composable
private fun rememberHighlightedCodeText(code: String, profile: CodeSyntaxProfile?): AnnotatedString {
    if (profile == null || code.isEmpty() || code.length > MAX_HIGHLIGHT_CHARS) {
        return remember(code) { AnnotatedString(code) }
    }
    val palette = if (Theme[colors][background].luminance() < 0.5f) SyntaxColors.Dark else SyntaxColors.Light
    var asyncSpans by remember(code, profile) { mutableStateOf<Pair<String, List<CodeSpan>>?>(null) }
    val spans = if (code.length <= SYNC_HIGHLIGHT_LIMIT) {
        remember(code, profile) { tokenizeCode(code, profile) }
    } else {
        LaunchedEffect(code, profile) {
            val computed = withContext(Dispatchers.Default) { tokenizeCode(code, profile) }
            asyncSpans = code to computed
        }
        asyncSpans?.takeIf { it.first == code }?.second.orEmpty()
    }
    return remember(code, spans, palette) { highlightedCode(code, spans, palette) }
}

@Composable
private fun CodeCopyPill(text: String, enabled: Boolean) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val words = LocalDesignWords.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPY_CONFIRM_MS)
            copied = false
        }
    }
    val tint = Theme[colors][if (enabled) textSecondary else textTertiary]
    UnstyledButton(
        onClick = {
            if (!enabled) return@UnstyledButton
            scope.launch { runCatching { clipboard.setClipEntry(plainTextClipEntry(text)) }.onSuccess { copied = true } }
        },
        enabled = enabled,
        modifier = Modifier.heightIn(min = 32.dp).clip(RoundedCornerShape(Theme[radii][radiusSmall])),
        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
    ) {
        Row(
            Modifier
                .clip(CircleShape)
                .background(Theme[colors][surface3])
                .border(1.dp, Theme[colors][stroke], CircleShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(if (copied) Lucide.Check else Lucide.Copy, contentDescription = null, tint = tint, modifier = Modifier.size(11.dp))
            Text(if (copied) words.copied else words.copy, style = Theme[typography][caption], color = tint)
        }
    }
}

/** Unified diff card with file header, addition and removal counts, and theme-aware line tinting. */
internal object ScreenDiffCard : A2uiComponent {
    val DiffProperty = A2uiProperty.dynamicString("diff", required = true, description = "Unified diff lines (+, -, @@, or context).")
    val FilePathProperty = A2uiProperty.dynamicString("filePath", description = "Optional file path shown in the header.")
    val SummaryProperty = A2uiProperty.dynamicString("summary", description = "Optional short summary of the change.")

    override val name: String = "DiffCard"
    override val description: String = "Displays a unified code diff with file header, change counts, and color-coded lines."
    override val properties: List<A2uiProperty<*>> =
        listOf(A2uiBasicCatalogV1.WeightProperty, DiffProperty, FilePathProperty, SummaryProperty)

    @Composable
    override fun A2uiComponentScope.isReady(properties: A2uiComponentProperties): Boolean = properties.bind(DiffProperty) != null

    @Composable
    override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        val rawDiff = properties.bind(DiffProperty) ?: return
        val filePath = properties.bind(FilePathProperty)?.trim()?.takeIf { it.isNotEmpty() }
        val summary = properties.bind(SummaryProperty)?.trim()?.takeIf { it.isNotEmpty() }
        val parsed = remember(rawDiff) { parseDiff(rawDiff) }
        val shape = RoundedCornerShape(Theme[radii][radiusMedium])

        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(modifier.fillMaxWidth().clip(shape).background(Theme[colors][well]).border(1.dp, Theme[colors][stroke], shape)) {
                Column(
                    Modifier.fillMaxWidth().background(Theme[colors][surface2]).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = filePath ?: DEFAULT_DIFF_LABEL,
                            style = Theme[typography][label],
                            color = Theme[colors][text],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (parsed.added > 0 || parsed.removed > 0) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("+${parsed.added}", style = Theme[typography][caption].copy(fontWeight = FontWeight.SemiBold), color = Theme[colors][success])
                                Text("-${parsed.removed}", style = Theme[typography][caption].copy(fontWeight = FontWeight.SemiBold), color = Theme[colors][danger])
                            }
                        }
                    }
                    if (summary != null) {
                        Text(summary, style = Theme[typography][caption], color = Theme[colors][textSecondary])
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
                BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).widthIn(min = maxWidth).width(IntrinsicSize.Max)) {
                        parsed.lines.forEach { line ->
                            val bg = when (line.kind) {
                                DiffLineKind.Added -> Theme[colors][successSoft]
                                DiffLineKind.Removed -> Theme[colors][dangerSoft]
                                DiffLineKind.Hunk -> Theme[colors][accentSoft]
                                DiffLineKind.FileHeader, DiffLineKind.Context -> Color.Transparent
                            }
                            val fg = when (line.kind) {
                                DiffLineKind.Added -> Theme[colors][success]
                                DiffLineKind.Removed -> Theme[colors][danger]
                                DiffLineKind.Hunk -> Theme[colors][accentText]
                                DiffLineKind.FileHeader -> Theme[colors][textTertiary]
                                DiffLineKind.Context -> Theme[colors][text]
                            }
                            Text(
                                text = line.text,
                                style = Theme[typography][code].copy(textDirection = TextDirection.Ltr),
                                color = fg,
                                softWrap = false,
                                modifier = Modifier.fillMaxWidth().background(bg).padding(horizontal = 12.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class DiffLine(val text: String, val kind: DiffLineKind)
private data class ParsedDiff(val lines: List<DiffLine>, val added: Int, val removed: Int)

private fun parseDiff(rawDiff: String): ParsedDiff {
    val normalized = normalizeCodeLines(rawDiff)
    if (normalized.isEmpty()) return ParsedDiff(emptyList(), added = 0, removed = 0)
    val rawLines = normalized.split('\n')
    val kinds = classifyDiffLines(rawLines)
    val shownCount = rawLines.size.coerceAtMost(DIFF_CARD_MAX_LINES)
    val lines = List(shownCount) { i -> DiffLine(trimDiffLine(rawLines[i]), kinds[i]) }
    return ParsedDiff(
        lines = lines,
        added = kinds.count { it == DiffLineKind.Added },
        removed = kinds.count { it == DiffLineKind.Removed },
    )
}

/** Approval prompt card with title, optional details, and Deny and Approve buttons routed through A2UI dispatchAction. */
internal object ScreenQuickApproval : A2uiComponent {
    val TitleProperty = A2uiProperty.dynamicString("title", required = true, description = "Short heading for the approval prompt.")
    val DetailsProperty = A2uiProperty.dynamicString("details", description = "Optional supporting details for the prompt.")
    val SummaryProperty = A2uiProperty.dynamicString("summary", description = "Optional short summary shown when details is omitted.")
    val ApproveLabelProperty = A2uiProperty.dynamicString("approveLabel", description = "Optional approve button label. Defaults to Approve.")
    val DenyLabelProperty = A2uiProperty.dynamicString("denyLabel", description = "Optional deny button label. Defaults to Deny.")
    val ApproveActionProperty = A2uiProperty.action("approveAction", required = true, description = "Action dispatched when approved.")
    val DenyActionProperty = A2uiProperty.action("denyAction", required = true, description = "Action dispatched when denied.")

    override val name: String = "QuickApproval"
    override val description: String = "Displays an approval card with title, optional details, and Approve and Deny action buttons."
    override val properties: List<A2uiProperty<*>> = listOf(
        A2uiBasicCatalogV1.WeightProperty, TitleProperty, DetailsProperty, SummaryProperty,
        ApproveLabelProperty, DenyLabelProperty, ApproveActionProperty, DenyActionProperty,
    )

    @Composable
    override fun A2uiComponentScope.isReady(properties: A2uiComponentProperties): Boolean =
        properties.bind(TitleProperty) != null && properties[ApproveActionProperty] != null && properties[DenyActionProperty] != null

    @Composable
    override fun A2uiComponentScope.Content(properties: A2uiComponentProperties, modifier: Modifier) {
        val title = properties.bind(TitleProperty) ?: return
        val approveAction = properties[ApproveActionProperty] ?: return
        val denyAction = properties[DenyActionProperty] ?: return
        val details = properties.bind(DetailsProperty)?.trim()?.takeIf { it.isNotEmpty() }
            ?: properties.bind(SummaryProperty)?.trim()?.takeIf { it.isNotEmpty() }
        val approveLabel = properties.bind(ApproveLabelProperty)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_APPROVE_LABEL
        val denyLabel = properties.bind(DenyLabelProperty)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_DENY_LABEL
        val currentApprove by rememberUpdatedState(approveAction)
        val currentDeny by rememberUpdatedState(denyAction)

        Surface(
            modifier = modifier.fillMaxWidth(),
            color = Theme[colors][surface2],
            border = BorderStroke(1.dp, Theme[colors][stroke]),
            shape = RoundedCornerShape(Theme[radii][radiusLarge]),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = Theme[colors][text])
                    if (details != null) {
                        Text(details, style = MaterialTheme.typography.bodySmall, color = Theme[colors][textSecondary])
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { dispatchAction(currentDeny) },
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(denyLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Button(onClick = { dispatchAction(currentApprove) }, modifier = Modifier.weight(1f)) {
                        Text(approveLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

private const val DEFAULT_CODE_LABEL = "code"
private const val DEFAULT_DIFF_LABEL = "Diff"
private const val DEFAULT_APPROVE_LABEL = "Approve"
private const val DEFAULT_DENY_LABEL = "Deny"
private const val COPY_CONFIRM_MS = 1_500L
private const val SYNC_HIGHLIGHT_LIMIT = 4_000
private const val MAX_HIGHLIGHT_CHARS = 32_000
private const val DIFF_CARD_MAX_LINES = 400
private val MAX_LANGUAGE_BADGE_WIDTH = 96.dp

@Preview(name = "Custom A2UI Catalog Light", widthDp = 360)
@Composable
private fun AgentScreenCustomCatalogLightPreview() = AgentScreenCustomCatalogPreviewContent(ColorScheme.Light)

@Preview(name = "Custom A2UI Catalog Dark", widthDp = 360)
@Composable
private fun AgentScreenCustomCatalogDarkPreview() = AgentScreenCustomCatalogPreviewContent(ColorScheme.Dark)

@Composable
private fun AgentScreenCustomCatalogPreviewContent(scheme: ColorScheme) {
    val context = LocalContext.current
    val catalog = remember(context) { kylleneA2uiCatalog(context) }
    val surfaceModel = rememberA2uiPreviewSurface(
        catalog = catalog,
        jsonMessages = listOf(
            """{"version":"v0.9","createSurface":{"surfaceId":"custom-preview","catalogId":"${A2uiBasicCatalogV1.CatalogId}"}}""",
            """{"version":"v0.9","updateComponents":{"surfaceId":"custom-preview","components":[
                {"id":"root","component":"Column","children":["code","diff","approval"]},
                {"id":"code","component":"CodeBlock","title":"Greeting.kt","language":"kotlin","code":"// Sample greeting helper\nfun greet(name: String, count: Int = 1) {\n    return \"Hello, ${'$'}name\"\n}"},
                {"id":"diff","component":"DiffCard","filePath":"src/Greeting.kt","summary":"Trim trailing space","diff":"@@ -1,1 +1,1 @@\n-fun greet(n: String) = \"Hi \"\n+fun greet(n: String) = \"Hi\""},
                {"id":"approval","component":"QuickApproval","title":"Apply formatting update?","details":"Updates 1 sample file.","approveAction":{"event":{"name":"approve_format","context":{}}},"denyAction":{"event":{"name":"deny_format","context":{}}}}
            ]}}""".trimIndent(),
        ),
    )
    HermesTheme(scheme) {
        MaterialTheme(colorScheme = materialColors(), shapes = materialShapes(), typography = materialType()) {
            CompositionLocalProvider(
                LocalContentColor provides Theme[colors][text],
                LocalAgentScreenAllowsInput provides true,
            ) {
                Box(Modifier.fillMaxWidth().background(Theme[colors][surface]).padding(12.dp)) {
                    A2uiSurface(surfaceModel = surfaceModel)
                }
            }
        }
    }
}
