package dev.hermeskotlin.ui.sessions

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class MoveToProjectSheetTest {
    private val chat = SessionSummary(id = "s1", title = "Older work", cwd = "/srv/herald")

    private val projects = listOf(
        // The chat is in this one: moving it there would be no move.
        Project(id = "p_herald", label = "herald", path = "/srv/herald", sessionCount = 3, sessionIds = setOf("s1")),
        Project(id = "p_site", label = "site", path = "/srv/site", sessionCount = 1),
        // Home has no folder to move into.
        Project(id = ProjectsApi.NO_PROJECT_ID, label = "Home", path = null, sessionCount = 4, isNoProject = true),
    )

    @Test
    fun onlyProjectsTheChatCouldMoveToAreOffered() = runComposeUiTest {
        setContent {
            HermesTheme(ColorScheme.Dark) {
                MoveToProjectSheet(session = chat, projects = projects, onMove = { _, _ -> }, onDismiss = {})
            }
        }

        onNodeWithText("Move to project").assertExists()
        onNodeWithText("site").assertExists()
        onNodeWithText("herald").assertDoesNotExist()
        onNodeWithText("Home").assertDoesNotExist()
    }

    @Test
    fun pickingAProjectAsksToMoveTheChatThere() = runComposeUiTest {
        var moved: Pair<String, String>? = null
        setContent {
            HermesTheme(ColorScheme.Dark) {
                MoveToProjectSheet(
                    session = chat,
                    projects = projects,
                    onMove = { session, project -> moved = session.id to project.id },
                    onDismiss = {},
                )
            }
        }

        onNodeWithText("site").performClick()

        assertEquals("s1" to "p_site", moved)
    }
}
