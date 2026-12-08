package dev.hermeskotlin.ui.chat

import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.catalog.A2uiBasicCatalogV1
import androidx.a2ui.compose.ui.tooling.preview.A2uiPreviewParameterProvider
import androidx.a2ui.compose.ui.tooling.preview.A2uiSurfaceModelFactory
import androidx.a2ui.compose.ui.tooling.preview.rememberA2uiPreviewSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.a2ui.A2uiSurface
import androidx.compose.material3.a2ui.catalog.MaterialA2uiBasicCatalogV1Defaults
import androidx.compose.material3.a2ui.catalog.materialA2uiBasicCatalogV1
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.display
import dev.hermeskotlin.designsystem.heading
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.onAccent
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.radiusXLarge
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.title
import dev.hermeskotlin.designsystem.typography

private const val BASIC_CATALOG_ID = "https://a2ui.org/specification/v0_9/catalogs/basic/catalog.json"

@Composable
private fun previewAgentScreenCatalog(): A2uiCatalog {
    val context = LocalContext.current
    return remember(context) {
        materialA2uiBasicCatalogV1(
            image = MaterialA2uiBasicCatalogV1Defaults.image(ScreenImages),
            video = MaterialA2uiBasicCatalogV1Defaults.video(ScreenVideos),
            audioPlayer = MaterialA2uiBasicCatalogV1Defaults.audioPlayer(ScreenAudio),
            functions = A2uiBasicCatalogV1.Functions(context),
            row = ScreenRow, list = ScreenList, card = ScreenCard, button = ScreenButton, textField = ScreenTextField,
        )
    }
}

/** Representative A2UI payloads covering Kyllene's catalog overrides and basic catalog examples. */
internal class AgentScreenPreviewSamples : A2uiPreviewParameterProvider(
    catalogProvider = { previewAgentScreenCatalog() },
    namedJsonMessages = linkedMapOf(
        "CatalogOverrides" to listOf(
            """{"version":"v0.9","createSurface":{"surfaceId":"preview-catalog","catalogId":"$BASIC_CATALOG_ID"}}""",
            """{"version":"v0.9","updateComponents":{"surfaceId":"preview-catalog","components":[""" +
                """{"id":"root","component":"Card","child":"body"},""" +
                """{"id":"body","component":"Column","children":["header","nested","note_field","actions"]},""" +
                """{"id":"header","component":"Row","justify":"spaceBetween","align":"center","children":["title","tag"]},""" +
                """{"id":"title","component":"Text","text":"Nightly backup schedule","variant":"h4"},""" +
                """{"id":"tag","component":"Text","text":"02:00 UTC","variant":"caption"},""" +
                """{"id":"nested","component":"Card","child":"checks"},""" +
                """{"id":"checks","component":"List","children":["item_1","item_2"]},""" +
                """{"id":"item_1","component":"Text","text":"Keep 14 daily snapshots"},""" +
                """{"id":"item_2","component":"Text","text":"Verify archive checksums"},""" +
                """{"id":"note_field","component":"TextField","label":"Note","value":{"path":"/note"},"variant":"shortText"},""" +
                """{"id":"actions","component":"Row","children":["save_btn","later_btn"]},""" +
                """{"id":"save_btn","component":"Button","child":"save_lbl","variant":"primary","action":{"event":{"name":"save","context":{}}}},""" +
                """{"id":"save_lbl","component":"Text","text":"Apply"},""" +
                """{"id":"later_btn","component":"Button","child":"later_lbl","action":{"event":{"name":"later","context":{}}}},""" +
                """{"id":"later_lbl","component":"Text","text":"Later"}""" +
                """]}}""",
            """{"version":"v0.9","updateDataModel":{"surfaceId":"preview-catalog","value":{"note":"NAS volume 1"}}}""",
        ),
        "SimpleLoginForm" to listOf(
            """{"version":"v0.9","createSurface":{"surfaceId":"preview-login","catalogId":"$BASIC_CATALOG_ID","sendDataModel":true}}""",
            """{"version":"v0.9","updateComponents":{"surfaceId":"preview-login","components":[""" +
                """{"id":"root","component":"Column","align":"stretch","children":["title","user","pass","submit"]},""" +
                """{"id":"title","component":"Text","text":"Login","variant":"h2"},""" +
                """{"id":"user","component":"TextField","label":"Username","value":{"path":"/username"},"variant":"shortText"},""" +
                """{"id":"pass","component":"TextField","label":"Password","value":{"path":"/password"},"variant":"obscured"},""" +
                """{"id":"submit","component":"Button","child":"submit_lbl","variant":"primary","action":{"event":{"name":"login_submitted","context":{}}}},""" +
                """{"id":"submit_lbl","component":"Text","text":"Sign In"}""" +
                """]}}""",
        ),
        "FlightStatus" to listOf(
            """{"version":"v0.9","createSurface":{"surfaceId":"preview-flight","catalogId":"$BASIC_CATALOG_ID"}}""",
            """{"version":"v0.9","updateComponents":{"surfaceId":"preview-flight","components":[""" +
                """{"id":"root","component":"Card","child":"col"},""" +
                """{"id":"col","component":"Column","align":"stretch","children":["top","route","div","times"]},""" +
                """{"id":"top","component":"Row","justify":"spaceBetween","align":"center","children":["num","date"]},""" +
                """{"id":"num","component":"Text","text":{"path":"/flightNumber"},"variant":"h3"},""" +
                """{"id":"date","component":"Text","text":{"call":"formatDate","args":{"value":{"path":"/date"},"format":"E, MMM d"},"returnType":"string"},"variant":"caption"},""" +
                """{"id":"route","component":"Row","align":"center","children":["orig","arrow","dest"]},""" +
                """{"id":"orig","component":"Text","text":{"path":"/origin"},"variant":"h2"},""" +
                """{"id":"arrow","component":"Text","text":"\u2192","variant":"h2"},""" +
                """{"id":"dest","component":"Text","text":{"path":"/destination"},"variant":"h2"},""" +
                """{"id":"div","component":"Divider"},""" +
                """{"id":"times","component":"Row","justify":"spaceBetween","children":["dep","status","arr"]},""" +
                """{"id":"dep","component":"Text","text":"10:15 AM","variant":"h4"},""" +
                """{"id":"status","component":"Text","text":{"path":"/status"},"variant":"body"},""" +
                """{"id":"arr","component":"Text","text":"2:30 PM","variant":"h4"}""" +
                """]}}""",
            """{"version":"v0.9","updateDataModel":{"surfaceId":"preview-flight","value":{"flightNumber":"OS 87","date":"2025-12-15","origin":"Vienna","destination":"New York","status":"On Time"}}}""",
        ),
    ),
)

@Composable
private fun previewMaterialColors(dark: Boolean) = (if (dark) darkColorScheme() else lightColorScheme()).copy(
    primary = Theme[colors][accent],
    onPrimary = Theme[colors][onAccent],
    primaryContainer = Theme[colors][accentSoft],
    onPrimaryContainer = Theme[colors][accentText],
    secondary = Theme[colors][accent],
    onSecondary = Theme[colors][onAccent],
    secondaryContainer = Theme[colors][accentSoft],
    onSecondaryContainer = Theme[colors][accentText],
    background = Theme[colors][surface],
    onBackground = Theme[colors][text],
    surface = Theme[colors][surface],
    onSurface = Theme[colors][text],
    surfaceVariant = Theme[colors][surface2],
    onSurfaceVariant = Theme[colors][textSecondary],
    surfaceContainerLowest = Theme[colors][surface],
    surfaceContainerLow = Theme[colors][surface2],
    surfaceContainer = Theme[colors][surface2],
    surfaceContainerHigh = Theme[colors][surface3],
    surfaceContainerHighest = Theme[colors][surface3],
    outline = Theme[colors][strokeStrong],
    outlineVariant = Theme[colors][stroke],
    error = Theme[colors][danger],
    errorContainer = Theme[colors][dangerSoft],
    onErrorContainer = Theme[colors][danger],
)

@Composable
private fun previewMaterialType(): Typography {
    val display = Theme[typography][display]
    val title = Theme[typography][title]
    val heading = Theme[typography][heading]
    val body = Theme[typography][body]
    val small = Theme[typography][bodySmall]
    val label = Theme[typography][label]
    val caption = Theme[typography][caption]
    val strong = body.copy(fontWeight = FontWeight.SemiBold)
    return Typography(
        displayLarge = display, displayMedium = display, displaySmall = display,
        headlineLarge = title, headlineMedium = heading, headlineSmall = heading,
        titleLarge = heading, titleMedium = strong, titleSmall = label,
        bodyLarge = body, bodyMedium = body, bodySmall = small,
        labelLarge = label, labelMedium = label, labelSmall = caption,
    )
}

@Composable
private fun previewMaterialShapes(): Shapes = Shapes(
    extraSmall = RoundedCornerShape(Theme[radii][radiusSmall]),
    small = RoundedCornerShape(Theme[radii][radiusSmall]),
    medium = RoundedCornerShape(Theme[radii][radiusMedium]),
    large = RoundedCornerShape(Theme[radii][radiusLarge]),
    extraLarge = RoundedCornerShape(Theme[radii][radiusXLarge]),
)

@Composable
private fun PreviewAgentScreenFrame(dark: Boolean, quiet: Boolean = false, content: @Composable () -> Unit) {
    HermesTheme(if (dark) ColorScheme.Dark else ColorScheme.Light) {
        val mapped = previewMaterialColors(dark)
        val cardShape = RoundedCornerShape(Theme[radii][radiusLarge])
        MaterialTheme(
            colorScheme = if (quiet) mapped.quieted() else mapped,
            shapes = previewMaterialShapes(),
            typography = previewMaterialType(),
        ) {
            CompositionLocalProvider(
                LocalContentColor provides Theme[colors][text],
                LocalAgentScreenLoadsRemoteImages provides false,
                LocalAgentScreenAllowsInput provides !quiet,
            ) {
                Box(Modifier.fillMaxWidth().background(Theme[colors][background]).padding(12.dp)) {
                    Box(
                        Modifier.fillMaxWidth().clip(cardShape).background(Theme[colors][surface])
                            .border(1.dp, Theme[colors][if (quiet) stroke else accentSoft], cardShape)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) { content() }
                }
            }
        }
    }
}

@Preview(name = "Dark", widthDp = 360)
@Composable
private fun AgentScreenSamplesDarkPreview(
    @PreviewParameter(AgentScreenPreviewSamples::class) factory: A2uiSurfaceModelFactory,
) = PreviewAgentScreenFrame(dark = true) { A2uiSurface(surfaceModel = factory.create()) }

@Preview(name = "Light", widthDp = 360)
@Composable
private fun AgentScreenSamplesLightPreview(
    @PreviewParameter(AgentScreenPreviewSamples::class) factory: A2uiSurfaceModelFactory,
) = PreviewAgentScreenFrame(dark = false) { A2uiSurface(surfaceModel = factory.create()) }

@Preview(name = "QuietCard", widthDp = 360)
@Composable
private fun AgentScreenQuietCardPreview() {
    val surface = rememberA2uiPreviewSurface(
        catalog = previewAgentScreenCatalog(),
        jsonMessages = listOf(
            """{"version":"v0.9","createSurface":{"surfaceId":"preview-quiet","catalogId":"$BASIC_CATALOG_ID"}}""",
            """{"version":"v0.9","updateComponents":{"surfaceId":"preview-quiet","components":[""" +
                """{"id":"root","component":"Column","children":["heading","btn"]},""" +
                """{"id":"heading","component":"Text","text":"Answered card in history","variant":"h4"},""" +
                """{"id":"btn","component":"Button","child":"btn_lbl","variant":"primary","action":{"event":{"name":"confirm","context":{}}}},""" +
                """{"id":"btn_lbl","component":"Text","text":"Confirmed"}""" +
                """]}}""",
        ),
    )
    PreviewAgentScreenFrame(dark = true, quiet = true) { A2uiSurface(surfaceModel = surface) }
}
