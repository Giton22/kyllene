package dev.hermeskotlin.ui.connect

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.gateway.GatewayStatus
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.ProbeResult
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.signin.SignInUiState
import dev.hermeskotlin.ui.signin.SignInView
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ConnectScreenDesktopFlowTest {

    @Test
    fun enterTestsAndSecondEnterContinuesToSignInRegardlessOfHelpRows() =
        runDesktopComposeUiTest(width = 1280, height = 840) {
            val koin = koinApplication {
                modules(module { single<KeyValueStore> { InMemoryKeyValueStore() } })
            }
            val url = TextFieldState()
            var uiState by mutableStateOf(ConnectUiState())
            var tested = 0
            var continued: ProbeResult.Reachable? = null
            val access = AccessToken(TextFieldState(), TextFieldState(), saved = false, onForget = {})
            val pangolin = PangolinToken(TextFieldState(), TextFieldState(), saved = false, onForget = {})
            val cert = ClientCert(alias = null, onPick = {}, onClear = {})

            setContent {
                KoinIsolatedContext(koin) {
                    HermesTheme(ColorScheme.Dark) {
                        CompositionLocalProvider(LocalDesktopLayout provides true) {
                            ConnectView(
                                url = url,
                                state = uiState,
                                access = access,
                                pangolin = pangolin,
                                cert = cert,
                                onTest = {
                                    tested++
                                    val parsed = GatewayUrl.parse(url.text.toString())
                                    uiState = ConnectUiState(
                                        result = ProbeResult.Reachable(
                                            url = parsed,
                                            status = GatewayStatus(
                                                version = "fixture",
                                                gatewayRunning = true,
                                                authRequired = true,
                                                authProviders = listOf("basic"),
                                            ),
                                        ),
                                    )
                                },
                                onContinue = { continued = it },
                                onCancel = null,
                                onImportBackup = {},
                            )
                        }
                    }
                }
            }

            try {
                val urlField = onNode(hasSetTextAction())
                urlField.assertIsFocused()
                val urlBefore = urlField.fetchSemanticsNode().boundsInRoot
                assertTrue(550f in urlBefore.left..urlBefore.right && 264f in urlBefore.top..urlBefore.bottom, "URL field bounds: $urlBefore")

                urlField.performTextInput("http://127.0.0.1:9119")
                urlField.performKeyInput { pressKey(Key.Enter) }
                runOnIdle { assertEquals(1, tested) }

                val urlAfter = urlField.fetchSemanticsNode().boundsInRoot
                assertEquals(urlBefore, urlAfter)

                val pangolinBounds = onNodeWithText("Behind Pangolin?").fetchSemanticsNode().boundsInRoot
                val continueBounds = onNodeWithText("Continue to sign in").fetchSemanticsNode().boundsInRoot
                assertTrue(continueBounds.top >= pangolinBounds.bottom)
                // Regression check: the old fixed smoke click at y=632 lands on the Pangolin row, not Continue.
                assertTrue(632f in pangolinBounds.top..pangolinBounds.bottom, "Pangolin bounds: $pangolinBounds")
                assertTrue(continueBounds.top > 632f, "Continue bounds: $continueBounds")

                // Refocusing the tested address field and pressing Enter advances to sign-in without fixed button coordinates.
                urlField.performClick()
                urlField.performKeyInput { pressKey(Key.Enter) }
                runOnIdle {
                    assertEquals(1, tested)
                    val target = assertNotNull(continued)
                    assertEquals("http://127.0.0.1:9119", target.url.value)
                }
            } finally {
                koin.close()
            }
        }

    @Test
    fun signInSubmitsOnEnterFromPasswordField() =
        runDesktopComposeUiTest(width = 1280, height = 840) {
            val username = TextFieldState()
            val password = TextFieldState()
            var signedIn = 0

            setContent {
                HermesTheme(ColorScheme.Dark) {
                    CompositionLocalProvider(LocalDesktopLayout provides true) {
                        SignInView(
                            host = "127.0.0.1",
                            notice = null,
                            state = SignInUiState(),
                            username = username,
                            password = password,
                            onSignIn = { signedIn++ },
                            onSignInWithBrowser = {},
                            onCancelBrowser = {},
                            onChangeGateway = {},
                        )
                    }
                }
            }

            val fields = onAllNodes(hasSetTextAction())
            fields[0].assertIsFocused()
            fields[0].performTextInput("fixture")
            fields[0].performKeyInput { pressKey(Key.Tab) }
            fields[1].assertIsFocused()
            fields[1].performTextInput("fixture")
            fields[1].performKeyInput { pressKey(Key.Enter) }
            runOnIdle {
                assertEquals("fixture", username.text.toString())
                assertEquals("fixture", password.text.toString())
                assertEquals(1, signedIn)
            }
        }
}
