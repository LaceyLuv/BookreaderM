package org.bookreader.mobile.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.runBlocking
import org.bookreader.mobile.settings.GlobalReaderSettingsRead
import org.bookreader.mobile.settings.ReaderSettingsGesture
import org.bookreader.mobile.settings.TxtReadingMode
import org.bookreader.mobile.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MainActivityLaunchTest {
    @get:Rule(order = 0) val onboardingRule = org.bookreader.mobile.ui.OnboardingTestSupport(firstLaunch = true)
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    @Test fun launcherStartsAtLibraryAndActivityRecreationKeepsSelectedTab() {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("onboarding_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("onboarding_reading_mode_PAGES").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("onboarding_next").performScrollTo().performClick()
        compose.onNodeWithTag("onboarding_gesture_LONG_PRESS").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("onboarding_complete").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("onboarding_dialog").fetchSemanticsNodes().isEmpty()
        }
        val app = compose.activity.applicationContext
        assertTrue(AndroidOnboardingStore(app.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE))
            .isCompleted().getOrThrow())
        val stored = runBlocking { androidGlobalReaderSettingsAccess(app).loadGlobal() } as GlobalReaderSettingsRead.Ready
        assertNotNull(stored.value.row)
        assertEquals(TxtReadingMode.PAGES, stored.value.global.readingMode)
        assertEquals(ReaderSettingsGesture.LONG_PRESS, stored.value.global.settingsGesture)
        compose.onNodeWithTag("tab_LIBRARY").assertIsSelected()
        // A fresh installation must complete the real Android Room open/query successfully.
        // Loading or database error must not pass merely because navigation is available.
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithTag("library_empty").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("library_empty").assertIsDisplayed()
        compose.onNodeWithTag("tab_SETTINGS").performClick().assertIsSelected()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("onboarding_dialog").assertDoesNotExist()
        compose.onNodeWithTag("tab_SETTINGS").assertIsSelected()
    }
}
