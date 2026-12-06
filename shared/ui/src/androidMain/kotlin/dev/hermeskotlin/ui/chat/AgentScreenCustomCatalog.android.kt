package dev.hermeskotlin.ui.chat

import androidx.a2ui.compose.runtime.A2uiComponentProperties
import androidx.a2ui.compose.runtime.A2uiComponentScope
import androidx.a2ui.compose.runtime.A2uiProperty
import androidx.a2ui.compose.ui.A2uiComponent
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalLayoutDirection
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
import dev.hermeskotlin.core.chat.AgentScreen
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesignWords
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.plainTextClipEntry
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Custom Kyllene A2UI components registered alongside the Basic Catalog v1 components. */
internal val kylleneCustomA2uiComponents: List<A2uiComponent> = listOf(
    ScreenCodeBlock,
    ScreenDiffCard,
    ScreenQuickApproval,
)

/** Bordered monospace code block with optional title or file name, language label, and local copy pill. */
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
        val shown = remember(rawCode) { rawCode.replace("\r\n", "\n").trimEnd('\n') }
        val shape = RoundedCornerShape(Theme[radii][radiusMedium])

        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(modifier.fillMaxWidth().clip(shape).background(Theme[colors][well]).border(1.dp, Theme[colors][stroke], shape)) {
                Row(
                    Modifier.fillMaxWidth().background(Theme[colors][surface2]).padding(start = 12.dp, end = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                        Text(language, style = Theme[typography][caption], color = Theme[colors][textTertiary], maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    CodeCopyPill(text = shown, enabled = LocalAgentScreenAllowsInput.current)
                }
                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text(shown, style = Theme[typography][code].copy(textDirection = TextDirection.Ltr), color = Theme[colors][text], softWrap = false)
                }
            }
        }
    }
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
    val tint = Theme[colors][textTertiary]
    UnstyledButton(
        onClick = {
            if (!enabled) return@UnstyledButton
            scope.launch { runCatching { clipboard.setClipEntry(plainTextClipEntry(text)) }.onSuccess { copied = true } }
        },
        enabled = enabled,
        modifier = Modifier.height(36.dp).clip(RoundedCornerShape(Theme[radii][radiusSmall])),
        contentPadding = PaddingValues(horizontal = 4.dp),
    ) {
        Row(
            Modifier.background(Theme[colors][surface3], CircleShape).padding(horizontal = 8.dp, vertical = 3.dp),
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
    val normalized = rawDiff.replace("\r\n", "\n").trimEnd('\n')
    if (normalized.isEmpty()) return ParsedDiff(emptyList(), added = 0, removed = 0)
    val rawLines = normalized.split('\n')
    val kinds = classifyDiffLines(rawLines)
    val lines = rawLines.indices.map { i -> DiffLine(rawLines[i], kinds[i]) }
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

@Preview(name = "Custom A2UI Catalog Light", widthDp = 360)
@Composable
private fun AgentScreenCustomCatalogLightPreview() = AgentScreenCustomCatalogPreviewContent(ColorScheme.Light, tag = "light")

@Preview(name = "Custom A2UI Catalog Dark", widthDp = 360)
@Composable
private fun AgentScreenCustomCatalogDarkPreview() = AgentScreenCustomCatalogPreviewContent(ColorScheme.Dark, tag = "dark")

@Composable
private fun AgentScreenCustomCatalogPreviewContent(scheme: ColorScheme, tag: String) {
    val screen = remember {
        AgentScreen(
            messages = listOf(
                """{"version":"v0.9","createSurface":{"surfaceId":"custom-preview","catalogId":"${A2uiBasicCatalogV1.CatalogId}"}}""",
                """{"version":"v0.9","updateComponents":{"surfaceId":"custom-preview","components":[
                    {"id":"root","component":"Column","children":["code","diff","approval"]},
                    {"id":"code","component":"CodeBlock","title":"Greeting.kt","language":"kotlin","code":"fun greet(name: String) =\n    \"Hello, ${'$'}name\""},
                    {"id":"diff","component":"DiffCard","filePath":"src/Greeting.kt","summary":"Trim trailing space","diff":"@@ -1,1 +1,1 @@\n-fun greet(n: String) = \"Hi \"\n+fun greet(n: String) = \"Hi\""},
                    {"id":"approval","component":"QuickApproval","title":"Apply formatting update?","details":"Updates 1 sample file.","approveAction":{"event":{"name":"approve_format","context":{}}},"denyAction":{"event":{"name":"deny_format","context":{}}}}
                ]}}""".trimIndent(),
            ),
            surfaceIds = setOf("custom-preview"),
            wait = true,
        )
    }
    HermesTheme(scheme) {
        Box(Modifier.fillMaxWidth().background(Theme[colors][surface]).padding(12.dp)) {
            AgentScreenSurface("preview-custom-$tag", screen, live = true, takesTaps = true, onAnswer = { _, _ -> }, onFail = { _, _ -> })
        }
    }
}
