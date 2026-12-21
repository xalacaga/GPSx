package com.gpsx.tv.ui

import android.content.res.Configuration
import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gpsx.tv.MainActivity
import com.gpsx.tv.R
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteNavigationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun everyPrimaryDestinationOpensWithDpadAndSelect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val destinations =
            listOf(
                Triple(1, "Recherche", "Tous les jeux rétro"),
                Triple(2, "Manettes", "Manettes Bluetooth"),
                Triple(3, "Diagnostics", "Santé de la session"),
                Triple(4, "Paramètres", "Préférences de lecture"),
                Triple(5, "À propos", "À propos de GPSx"),
            )

        destinations.forEach { (downPresses, navigationLabel, title) ->
            repeat(10) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT) }
            composeRule.onNode(hasText("Accueil") and hasClickAction()).assertIsFocused().assertIsSelected()
            repeat(downPresses) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            }
            val navigationNode = composeRule.onNode(hasText(navigationLabel) and hasClickAction())
            navigationNode.assertIsFocused()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)

            composeRule.waitUntil(timeoutMillis = 2_000) {
                composeRule.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(title).assertIsDisplayed()
            assertFullyWithinWindow(title)
            navigationNode.assertIsFocused().assertIsSelected()

            // With no NAS credentials, the settings screen can open the share editor.
            if (composeRule.onAllNodesWithTag("retro-share").fetchSemanticsNodes().isNotEmpty()) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                composeRule.onNodeWithTag("retro-share").assertDoesNotExist()
                composeRule.onNodeWithText(title).assertIsDisplayed()
            }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            composeRule.waitUntil(timeoutMillis = 2_000) {
                composeRule.onAllNodesWithText(greetingFor(java.time.LocalTime.now().hour)).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(greetingFor(java.time.LocalTime.now().hour)).assertIsDisplayed()
            composeRule.onNode(hasText("Accueil") and hasClickAction()).assertIsSelected()
        }
    }

    @Test
    fun englishConfigurationFallsBackToFrenchResources() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocale(Locale.ENGLISH)
        }
        val englishContext = context.createConfigurationContext(configuration)

        assertEquals("Accueil", englishContext.getString(R.string.nav_home))
        assertEquals("Votre PS5, sur le meilleur écran.", englishContext.getString(R.string.hero_title))
        assertEquals("À propos de GPSx", englishContext.getString(R.string.about_title))
        assertEquals("Révision installée", englishContext.getString(R.string.legal_build))
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun registrationFieldsTraverseWithVerticalDpad() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        repeat(10) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT) }
        composeRule.onNodeWithTag("console-ps5").performScrollTo()
            .performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        composeRule.waitUntil(timeoutMillis = 2_000) {
            composeRule.onAllNodesWithText("Session PS5").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("registration-host").performScrollTo()
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused()
        composeRule.onNodeWithTag("registration-host").performKeyInput { pressKey(Key.DirectionDown) }
        composeRule.onNodeWithTag("registration-pin").assertIsFocused()
        composeRule.onNodeWithTag("registration-pin").performKeyInput { pressKey(Key.DirectionDown) }
        composeRule.onNodeWithTag("registration-account-id").assertIsFocused()
        composeRule.onNodeWithTag("registration-account-id").performKeyInput { pressKey(Key.DirectionDown) }
        composeRule.onNodeWithTag("registration-submit").assertIsFocused()
        composeRule.onNodeWithTag("registration-submit").performKeyInput { pressKey(Key.DirectionUp) }
        composeRule.onNodeWithTag("registration-account-id").assertIsFocused()
    }

    private fun assertFullyWithinWindow(text: String) {
        val bounds = composeRule.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
        val displayMetrics = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics
        assertTrue("$text starts outside the window: $bounds", bounds.left >= 0f && bounds.top >= 0f)
        assertTrue(
            "$text ends outside the window: $bounds",
            bounds.right <= displayMetrics.widthPixels && bounds.bottom <= displayMetrics.heightPixels,
        )
    }

    @Test fun ps5SettingsCanBeChangedAndRestored() {
        composeRule.onNodeWithTag("console-ps5").performScrollTo().performClick()
        composeRule.onNode(hasText("Réglages") and hasClickAction()).performClick()
        composeRule.onNodeWithText("Réglages PS5").assertIsDisplayed()
        for ((label, count) in listOf("Qualité PS5" to StreamQuality.entries.size, "Codec PS5" to 3, "Tampon audio PS5" to 4)) {
            val row = composeRule.onNode(hasText(label) and hasClickAction()).performScrollTo()
            val text = androidx.compose.ui.semantics.SemanticsProperties.Text
            val original = row.fetchSemanticsNode().config[text]
            row.performClick()
            assertTrue(original != row.fetchSemanticsNode().config[text])
            repeat(count - 1) { row.performClick() }
            assertEquals(original, row.fetchSemanticsNode().config[text])
        }
    }

    @Test fun cloudAlternativesRequireAnExplicitChoiceAndBackCancels() {
        composeRule.onNodeWithTag("console-ps5").performScrollTo().performClick()
        composeRule.onNode(hasText("Cloud PS Plus") and hasClickAction()).performClick()
        composeRule.onNodeWithTag("psn-local-sign-in").performScrollTo().assertIsDisplayed()
        val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        composeRule.runOnIdle { assertTrue(composeRule.activity.window.attributes.flags and secure != 0) }
        composeRule.onNodeWithTag("npsso-input").assertDoesNotExist()
        composeRule.onNodeWithTag("psn-relay-sign-in").performScrollTo().performClick()
        composeRule.onNodeWithText("Autoriser le relais externe").assertExists()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        composeRule.onNodeWithText("Autoriser le relais externe").assertDoesNotExist()
        composeRule.onNodeWithTag("psn-manual").performScrollTo().performClick()
        composeRule.onNodeWithTag("npsso-input").performScrollTo().assertIsDisplayed()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        composeRule.onNodeWithTag("npsso-input").assertDoesNotExist()
        composeRule.onNodeWithTag("psn-local-sign-in").assertExists()
        composeRule.onNode(hasText("Réglages") and hasClickAction()).performClick()
        composeRule.onNodeWithText("Réglages PS5").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, composeRule.activity.window.attributes.flags and secure) }
    }
}
