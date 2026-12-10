package dev.hermeskotlin.ui.settings

import android.Manifest
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Settings › Voice › the wake phrase rows on the phone, above Dictation. Both
 * switches start off and the phrases start blank; only turning a phone switch on asks for the microphone; what's
 * typed is saved as [dev.hermeskotlin.wearlink.WakePhrases.normalize] keeps it, blank as none; the quiet spell is
 * picked in half seconds. No gateway row: the app sends nothing anywhere. Both switches' words say, in every language,
 * that without Android's on-device recognizer the device's recognition service is used, which may use the network,
 * and name the Background wake phrase switch as the only way either listens with the app out of view.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WakePhraseSettingsTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    private var settings by mutableStateOf(AppSettings())

    private fun show(initial: AppSettings = AppSettings()) {
        settings = initial
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                SettingsView(settings, GatewayInfo(), "https://fixture.example", { settings = it(settings) }, {}, {}, {})
            }
        }
    }

    private fun row(text: String): SemanticsNodeInteraction = composeRule.onNodeWithText(text).performScrollTo()

    /** The phrases' text field: the editable one between "Wake phrases" and "End after silence". */
    private fun phrasesField(): SemanticsNodeInteraction {
        // Both labels on screen first, then every position read at that same scroll.
        row(PHRASES)
        row(END)
        val title = composeRule.onNodeWithText(PHRASES).getUnclippedBoundsInRoot()
        val end = composeRule.onNodeWithText(END).getUnclippedBoundsInRoot()
        val fields = composeRule.onAllNodes(hasSetTextAction(), useUnmergedTree = true).fetchSemanticsNodes()
        val index = fields.indexOfFirst { node ->
            val top = node.boundsInRoot.top / composeRule.density.density
            top > title.top.value && top < end.top.value
        }
        assertTrue("no phrases field between \"$PHRASES\" and \"$END\"", index >= 0)
        return composeRule.onAllNodes(hasSetTextAction(), useUnmergedTree = true)[index]
    }

    private fun SemanticsNodeInteraction.typed(): String =
        fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    @Test
    fun theRowsSitAboveDictationAllOffAndBlank() {
        show()
        row(PHONE).assertIsOff()
        row(PHONE_DETAIL).assertExists()
        row(WATCH).assertIsOff()
        row(WATCH_DETAIL).assertExists()
        row(PHRASES_DETAIL).assertExists()
        row(END_DETAIL).assertExists()
        row("2.0 seconds").assertExists()
        assertEquals("", phrasesField().typed())

        // Every position read at one scroll, so they compare.
        fun at(text: String) = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot()
        val phone = at(PHONE)
        val watch = at(WATCH)
        val phrases = at(PHRASES)
        val end = at(END)
        val dictation = at("Dictation")
        assertTrue("the rows aren't in order", phone.bottom <= watch.top && watch.bottom <= phrases.top && phrases.bottom <= end.top)
        assertTrue("the rows aren't above Dictation", end.bottom < dictation.top)
        // The optional gateway transcription isn't part of this change, so it has no row.
        composeRule.onNodeWithText("Watch gateway transcription").assertDoesNotExist()
        assertEquals(AppSettings(), settings)
    }

    @Test
    fun bothSwitchesSayTheRecognitionServiceMayUseTheNetwork() {
        show()
        row(PHONE_DETAIL).assertExists()
        row(WATCH_DETAIL).assertExists()
        assertTrue(PHONE_DETAIL.endsWith(" $NETWORK") && WATCH_DETAIL.endsWith(" $NETWORK"))
    }

    @Test
    fun everyLanguageSaysTheRecognitionServiceMayUseTheNetwork() {
        val root = File("src/commonMain/composeResources")
        assertTrue("no strings under ${root.absolutePath}", root.isDirectory)
        assertEquals(NETWORK_BY_FOLDER.keys, root.listFiles { f -> f.isDirectory && f.name.startsWith("values") }.orEmpty().map { it.name }.toSet())
        NETWORK_BY_FOLDER.forEach { (folder, network) ->
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(root, "$folder/strings_voice.xml"))
            val strings = doc.getElementsByTagName("string")
            val text = (0 until strings.length).map { strings.item(it) as Element }.associate { it.getAttribute("name") to it.textContent }
            listOf("settings_phone_wake_detail", "settings_watch_wake_detail").forEach { key ->
                val detail = text.getValue(key)
                assertTrue("$folder: $key doesn't end with \"$network\": \"$detail\"", detail.endsWith(network) && detail.length > network.length)
            }
        }
    }

    @Test
    fun theRowsSayWhenEachSwitchListens() {
        show()
        row(PHONE_DETAIL).assertExists()
        row(BACKGROUND).assertIsOff()
        row(BACKGROUND_DETAIL).assertExists()
        row(WATCH_DETAIL).assertExists()
    }

    @Test
    fun everyLanguageNamesTheSwitchThatLetsItListenOutOfView() {
        NETWORK_BY_FOLDER.keys.forEach { folder ->
            val text = voiceStrings(folder)
            val phone = text.getValue("settings_phone_wake")
            val background = text.getValue("settings_phone_wake_background")
            assertTrue("$folder: the phone's words don't name \"$background\"", background in text.getValue("settings_phone_wake_detail"))
            assertTrue("$folder: the watch's words don't name \"$background\"", background in text.getValue("settings_watch_wake_detail"))
            assertTrue("$folder: the background switch's words don't name \"$phone\"", phone in text.getValue("settings_phone_wake_background_detail"))
            // With the screen off the phone listens only under the two options, and the phone's words say so.
            val always = text.getValue("settings_phone_wake_always")
            val charging = text.getValue("settings_phone_wake_charging")
            assertTrue("$folder: the phone's words don't name \"$always\"", always in text.getValue("settings_phone_wake_detail"))
            assertTrue("$folder: the phone's words don't name \"$charging\"", charging in text.getValue("settings_phone_wake_detail"))
            assertTrue("$folder: Always listen's words don't name \"$background\"", background in text.getValue("settings_phone_wake_always_detail"))
            assertTrue("$folder: the charging switch's words don't name \"$always\"", always in text.getValue("settings_phone_wake_charging_detail"))
        }
    }

    @Test
    fun theAlwaysListenRowsShowUnderBackgroundEachOffUntilTurnedOnAndAskForNothing() {
        show()
        composeRule.onNodeWithText(ALWAYS).assertDoesNotExist()
        composeRule.onNodeWithText(CHARGING).assertDoesNotExist()

        settings = AppSettings(phoneWake = true, phoneWakeBackground = true)
        composeRule.waitForIdle()
        row(ALWAYS).assertIsOff()
        row(ALWAYS_DETAIL).assertExists()
        row(CHARGING).assertIsOff()
        row(CHARGING_DETAIL).assertExists()

        row(ALWAYS).performClick()
        row(ALWAYS).assertIsOn()
        assertTrue(settings.phoneWakeAlways)
        assertFalse(settings.phoneWakeCharging)
        row(CHARGING).performClick()
        assertTrue(settings.phoneWakeCharging)
        row(ALWAYS).performClick()
        assertFalse(settings.phoneWakeAlways)
        assertTrue(settings.phoneWakeBackground)
        assertNull("the options asked for something", Shadows.shadowOf(composeRule.activity).lastRequestedPermission)

        // Background off, they go from view; what was chosen stays for when it's on again.
        settings = settings.copy(phoneWakeBackground = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(CHARGING).assertDoesNotExist()
        assertTrue(settings.phoneWakeCharging)
    }

    /** A language's voice strings by key, read from the catalogue's own file. */
    private fun voiceStrings(folder: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/commonMain/composeResources/$folder/strings_voice.xml"))
        val strings = doc.getElementsByTagName("string")
        return (0 until strings.length).map { strings.item(it) as Element }.associate { it.getAttribute("name") to it.textContent }
    }

    @Test
    fun theWatchSwitchOnlyStoresTheChoiceAndAsksForNothing() {
        show()
        row(WATCH).performClick()
        row(WATCH).assertIsOn()
        assertTrue(settings.watchWake)
        assertFalse(settings.phoneWake)
        assertNull("the watch's switch asked for the phone's microphone", Shadows.shadowOf(composeRule.activity).lastRequestedPermission)
        row(WATCH).performClick()
        assertFalse(settings.watchWake)
    }

    @Test
    fun thePhoneSwitchAsksForTheMicrophoneOnlyAsItsTurnedOnAndStaysOffWithout() {
        show()
        assertNull(Shadows.shadowOf(composeRule.activity).lastRequestedPermission)
        row(PHONE).performClick()
        val asked = Shadows.shadowOf(composeRule.activity).lastRequestedPermission
        assertTrue("turning it on didn't ask for the microphone", asked?.requestedPermissions?.contains(Manifest.permission.RECORD_AUDIO) == true)
        assertFalse("on without the microphone", settings.phoneWake)
        row(PHONE).assertIsOff()

        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        row(PHONE).performClick()
        row(PHONE).assertIsOn()
        assertTrue(settings.phoneWake)
        row(PHONE).performClick()
        row(PHONE).assertIsOff()
        assertFalse(settings.phoneWake)
    }

    @Test
    fun thePhrasesAreSavedAsKeptAndBlankSavesNone() {
        show(AppSettings(wakePhrases = "nova"))
        assertEquals("nova", phrasesField().typed())

        phrasesField().performTextReplacement("  Nova   nova  hey*there ")
        row(SAVE).performClick()
        assertEquals("Nova hey*there", settings.wakePhrases)
        assertEquals("Nova hey*there", phrasesField().typed())

        phrasesField().performTextReplacement("   ")
        row(SAVE).performClick()
        assertEquals("", settings.wakePhrases)
        // Nothing else changed with it.
        assertFalse(settings.phoneWake)
        assertFalse(settings.watchWake)
    }

    @Test
    fun theQuietSpellIsPickedInHalfSecondsAndShownClamped() {
        show(AppSettings(wakeEndSilenceMs = 2_300))
        row("2.5 seconds").performClick()
        composeRule.onNodeWithText("3.5 seconds").performScrollTo().performClick()
        assertEquals(3_500, settings.wakeEndSilenceMs)
        row("3.5 seconds").assertExists()
    }

    private class RegisterHostActivity : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                base.evaluate()
            }
        }
    }

    private companion object {
        const val PHONE = "Phone wake phrase"
        const val NETWORK = "With the app in view, without Android's on-device recognizer the device's recognition service is used and may use the network: it isn't guaranteed offline."
        const val PHONE_DETAIL = "With the app in view and a chat open, the phone can listen for up to 5 seconds when the app comes on screen or the screen turns on, using this phone's speech recognition. With the app out of view it listens only when “Background wake phrase” is on, and with the screen off only when “Always listen” or “Always listen while charging” is on too; background listening uses Android's on-device recognizer only. $NETWORK"
        const val BACKGROUND = "Background wake phrase"
        const val BACKGROUND_DETAIL = "With “Phone wake phrase” on, the phone can also listen for up to 5 seconds when the screen turns on with the app out of view and the phone unlocked, only with Android's on-device recognizer. The app requests standby while it's in view and posts a notification when standby starts."
        const val ALWAYS = "Always listen"
        const val ALWAYS_DETAIL = "With “Background wake phrase” on, the phone also listens all along with the app out of view while the screen is off or the phone is locked: Android's on-device recognizer, session after session, under the standby notification with Stop. With Battery Saver on and the phone unplugged, it listens up to 30 seconds at a time with a one-minute pause between (turning the screen on ends a pause), so a phrase said in a pause isn't heard. Uses more battery."
        const val CHARGING = "Always listen while charging"
        const val CHARGING_DETAIL = "As “Always listen”, only while the phone is charging. Unplugged, it goes back to listening when the screen turns on, unless “Always listen” is on."
        const val WATCH = "Watch wake phrase"
        const val WATCH_DETAIL = "While the watch app is in view, the watch can listen during the first 5 seconds after its screen turns on, using the watch's speech recognition. With the app out of view it listens only when “Background wake phrase” is on on the watch; background listening uses Android's on-device recognizer only. $NETWORK"
        const val PHRASES = "Wake phrases"
        const val PHRASES_DETAIL = "Separated by spaces; * matches inside a word. Left blank, neither the phone nor the watch listens, even with its switch on."
        const val SAVE = "Save phrases"
        const val END = "End after silence"
        const val END_DETAIL = "Only for requests a wake phrase started."

        /** The disclosure each language ends both switches' words with. */
        val NETWORK_BY_FOLDER = mapOf(
            "values" to NETWORK,
            "values-de" to "Bei sichtbarer App wird ohne den On-Device-Erkenner von Android der Erkennungsdienst des Geräts verwendet, der das Netzwerk nutzen kann: Offline ist nicht garantiert.",
            "values-es" to "Con la app en pantalla, sin el reconocedor en el dispositivo de Android se usa el servicio de reconocimiento del dispositivo, que puede usar la red: no se garantiza que funcione sin conexión.",
            "values-fr" to "Avec l'app à l'écran, sans la reconnaissance sur l'appareil d'Android, le service de reconnaissance de l'appareil est utilisé et peut utiliser le réseau : le hors ligne n'est pas garanti.",
            "values-hu" to "Amikor az alkalmazás a képernyőn van, az Android eszközön futó felismerője nélkül az eszköz felismerőszolgáltatása működik, amely a hálózatot is használhatja: az offline működés nem garantált.",
            "values-pt-rBR" to "Com o app na tela, sem o reconhecedor no dispositivo do Android é usado o serviço de reconhecimento do aparelho, que pode usar a rede: o funcionamento offline não é garantido.",
            "values-zh-rCN" to "应用在屏幕上时，如果没有 Android 的设备端识别器，会使用设备的识别服务，它可能会使用网络：不保证离线。",
        )
    }
}
