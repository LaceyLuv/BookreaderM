package org.bookreader.mobile.reader

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.StateRestorationTester
import org.bookreader.mobile.database.ReaderSettingsRows
import org.bookreader.mobile.settings.BookReaderPreferences
import org.bookreader.mobile.settings.LoadedReaderSettings
import org.bookreader.mobile.settings.ReaderSettings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ReaderSettingsDialogTest {
    @get:Rule val compose = createComposeRule()

    private fun open(epub: Boolean) {
        compose.setContent {
            ReaderSettingsDialog(TxtReaderState(), onRetry = {}, onSave = { _, _ -> }, epubMode = epub, onDismiss = {})
        }
    }

    private fun checkStableControls(epub: Boolean) {
        open(epub)
        val preview = compose.onNodeWithTag("reader_settings_preview")
        val initialSize = preview.fetchSemanticsNode().size
        for (tag in listOf("font_size_increase", "line_height_increase", "margin_increase")) {
            val button = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
            val bounds = button.fetchSemanticsNode().boundsInRoot
            repeat(3) {
                button.performClick()
                assertEquals(tag, bounds, button.fetchSemanticsNode().boundsInRoot)
                assertEquals(initialSize, preview.fetchSemanticsNode().size)
            }
        }
    }

    @Test fun draftSurvivesRecreationAndFailedSaveUntilAcknowledged() {
        val loaded = LoadedReaderSettings("fixture", ReaderSettings(), BookReaderPreferences(), ReaderSettingsRows(null, null))
        val state = mutableStateOf(TxtReaderState(phase = TxtReaderPhase.READY, settingsLoaded = loaded))
        var submitted: ReaderSettings? = null
        var dismissed = false
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            ReaderSettingsDialog(state.value, onRetry = { state.value = state.value.copy(settingsError = false) },
                onSave = { global, _ ->
                    submitted = global
                    state.value = state.value.copy(settingsSaving = true)
                }, onDismiss = { dismissed = true })
        }
        compose.onNodeWithTag("font_size_increase").performScrollTo().performClick()
        compose.onNodeWithTag("reader_settings_advanced").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("길게 누르기").performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("reader_settings_apply").performClick()
        compose.runOnIdle {
            assertEquals(19f, submitted?.fontSizeSp)
            assertEquals(org.bookreader.mobile.settings.TxtMenuGesture.LONG_PRESS, submitted?.txtMenuGesture)
            assertTrue(!dismissed)
            state.value = state.value.copy(settingsSaving = false, settingsError = true)
        }
        compose.onNodeWithText("다시 읽기").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(!dismissed) }
        compose.onNodeWithTag("reader_settings_apply").performClick()
        compose.runOnIdle {
            assertEquals(19f, submitted?.fontSizeSp)
            assertEquals(org.bookreader.mobile.settings.TxtMenuGesture.LONG_PRESS, submitted?.txtMenuGesture)
            state.value = state.value.copy(settingsSaving = false, settingsLoaded = loaded.copy(global = requireNotNull(submitted)))
        }
        compose.runOnIdle { assertTrue(dismissed) }
    }

    @Test fun txtControlsStayInPlace() = checkStableControls(epub = false)

    @Test fun epubControlsStayInPlace() = checkStableControls(epub = true)

    @Test fun expandingRevealsFirstSectionWithoutManualScrolling() {
        open(epub = false)
        val toggle = compose.onNodeWithTag("reader_settings_advanced").performScrollTo()
        val before = toggle.fetchSemanticsNode().boundsInRoot.top
        toggle.performClick()
        compose.waitForIdle()
        compose.onNodeWithText("내 글꼴 · 모든 책의 기본값").assertIsDisplayed()
        assertTrue(toggle.fetchSemanticsNode().boundsInRoot.top < before)
        toggle.performClick()
        compose.onNodeWithTag("reader_font_import").assertDoesNotExist()
        toggle.assertIsDisplayed()
    }
}
