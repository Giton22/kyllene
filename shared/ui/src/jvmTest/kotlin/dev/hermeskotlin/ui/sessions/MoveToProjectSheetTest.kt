package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.projects.Project
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test
    fun tappingTwiceWhileDismissingMovesOnlyOnce() = runComposeUiTest {
        var target by mutableStateOf<SessionSummary?>(chat)
        var calls = 0
        setContent {
            HermesTheme(ColorScheme.Dark) {
                MoveToProjectSheet(
                    session = target,
                    projects = projects,
                    onMove = { _, _ -> calls++ },
                    onDismiss = { target = null },
                )
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false

        onNodeWithText("site").performClick()
        mainClock.advanceTimeByFrame()
        onNodeWithText("site").performClick()

        assertEquals(1, calls)
    }

    @Test
    fun desktopLayoutRendersTargetsAndPicksOne() = runComposeUiTest {
        var moved: Pair<String, String>? = null
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides true) {
                HermesTheme(ColorScheme.Dark) {
                    MoveToProjectSheet(
                        session = chat,
                        projects = projects,
                        onMove = { session, project -> moved = session.id to project.id },
                        onDismiss = {},
                    )
                }
            }
        }

        onNodeWithText("site").assertExists()
        onNodeWithText("herald").assertDoesNotExist()
        onNodeWithText("site").performClick()

        assertEquals("s1" to "p_site", moved)
    }

    @Test
    fun phoneActionSheetHidesMoveForArchivedSingleProjectExternalAndCompressedChats() = runComposeUiTest {
        val archived = chat.copy(archived = true)
        val external = chat.copy(source = "telegram")
        val onlyOneFolder = listOf(
            Project(id = "p_herald", label = "herald", path = "/srv/herald", sessionCount = 3, sessionIds = setOf("s1")),
            Project(id = ProjectsApi.NO_PROJECT_ID, label = "Home", path = null, sessionCount = 4, isNoProject = true),
        )
        val compressedInOnlyProject = SessionSummary(
            id = "s1-tip",
            title = "Compressed work",
            cwd = "/srv/herald/sub",
            lineageIds = listOf("s1", "s1-tip"),
        )

        assertTrue(canMoveSessionToProject(chat, projects))
        assertFalse(canMoveSessionToProject(archived, projects))
        assertFalse(canMoveSessionToProject(chat, onlyOneFolder))
        assertFalse(canMoveSessionToProject(external, projects))
        assertFalse(canMoveSessionToProject(compressedInOnlyProject, onlyOneFolder))

        var shownSession by mutableStateOf<SessionSummary?>(archived)
        var shownProjects by mutableStateOf(projects)
        setContent {
            HermesTheme(ColorScheme.Dark) {
                SessionActionsSheet(
                    session = shownSession,
                    onDismiss = {},
                    onTogglePinned = {},
                    onRename = {},
                    onToggleArchived = {},
                    onDelete = {},
                    onMoveToProject = moveToProjectActionFor(shownSession, shownProjects) {},
                )
            }
        }

        // Archived chat: Move to project is hidden on phone.
        onNodeWithText("Move to project").assertDoesNotExist()

        // Chat in the only folder-backed project (+ Home): hidden on phone (no dead-end sheet).
        shownSession = chat
        shownProjects = onlyOneFolder
        waitForIdle()
        onNodeWithText("Move to project").assertDoesNotExist()

        // External messaging chat: hidden on phone.
        shownSession = external
        shownProjects = projects
        waitForIdle()
        onNodeWithText("Move to project").assertDoesNotExist()

        // Active local chat with another folder-backed project: shown on phone.
        shownSession = chat
        shownProjects = projects
        waitForIdle()
        onNodeWithText("Move to project").assertExists()
    }
}
