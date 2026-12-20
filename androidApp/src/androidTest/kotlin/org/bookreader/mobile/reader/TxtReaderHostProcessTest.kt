package org.bookreader.mobile.reader

import android.content.ComponentName
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bookreader.mobile.MainActivity
import org.bookreader.mobile.database.createAndroidDatabase
import org.bookreader.mobile.database.BookReaderDatabase
import org.bookreader.mobile.importing.TestSenderActivity
import org.bookreader.mobile.locator.TxtLocator
import org.bookreader.mobile.model.Book
import org.bookreader.mobile.model.ReadingProgress
import org.bookreader.mobile.repository.ProgressReadResult
import org.bookreader.mobile.repository.RoomProgressRepository
import org.bookreader.mobile.repository.RoomBookRepository
import org.bookreader.mobile.repository.LibraryState
import org.bookreader.mobile.ui.AppViewModel
import org.bookreader.mobile.ui.AndroidBookManagement
import org.bookreader.mobile.importing.DeleteResult
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Rule
import org.junit.Test

/** Two host-selected stages. The mandatory host script force-stops between them; no recreate claim. */
class TxtReaderHostProcessTest {
    @get:Rule(order = 0) val onboardingRule = org.bookreader.mobile.ui.OnboardingTestSupport()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private val proof get() = File(target.filesDir, "txt-host-committed.properties")
    private lateinit var observerDatabase: BookReaderDatabase

    @Before fun openFixtureObserver() {
        observerDatabase = createAndroidDatabase(target)
        // Force this stage's observer open before reader actions and durable-commit polling.
        runBlocking { withContext(Dispatchers.IO) { observerDatabase.bookDao().listBooks() } }
    }

    @After fun closeFixtureObserver() {
        try { compose.activityRule.scenario.close() }
        finally { if (::observerDatabase.isInitialized) observerDatabase.close() }
    }

    @Test fun prepareDurableReader() {
        val initialIds = runBlocking { withContext(Dispatchers.IO) {
            when (val library = RoomBookRepository(observerDatabase).loadBooks()) {
                is LibraryState.Content -> library.books.map { it.id }.toSet()
                LibraryState.Empty -> emptySet()
                else -> error("Fixture library read failed")
            }
        } }
        instrumentation.context.startActivity(Intent().apply {
            component = ComponentName(instrumentation.context, TestSenderActivity::class.java)
            putExtra("sendAction", Intent.ACTION_VIEW)
            putExtra("fixture", "reader-host")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        waitFor("reader_ready")
        val controller = reader()
        repeat(8) { compose.onNodeWithTag("reader_text").performTouchInput { swipeUp() } }
        // Finish the last fling/layout before capturing a fixed expected anchor. A
        // nonzero offset alone can still belong to an intermediate moving frame.
        compose.waitForIdle()
        compose.waitUntil(10_000) { controller.state.value.stableOffset?.let { it > 0 } == true }
        val expected = requireNotNull(controller.state.value.stableOffset)
        compose.waitUntil(10_000) { saved(controller.book)?.let { offset(it) == expected } == true }
        val committed = requireNotNull(saved(controller.book))
        assertEquals(expected, controller.state.value.stableOffset)
        assertFalse(controller.state.value.saveError)
        assertTrue("TOC host writes require a newly created fixture", controller.book.id !in initialIds)
        compose.readerControl("reader_toc").performClick()
        compose.waitUntil(10_000) { controller.toc.state.value.ready }
        compose.onNodeWithTag("toc_add_current").performClick()
        compose.onNodeWithTag("toc_title").performTextInput("강제 종료 후 유지할 목차")
        compose.onNodeWithTag("toc_save").performClick()
        compose.waitUntil(10_000) { controller.toc.state.value.let { it.ready && it.savedVersion == 1L } }
        val tocEdit = controller.toc.state.value.edits.single()
        assertEquals(expected, tocEdit.offset)
        assertEquals(committed, saved(controller.book))
        compose.onNodeWithTag("toc_close").performClick()
        compose.waitUntil(10_000) { controller.annotations.state.value.ready }
        compose.readerControl("reader_annotations").performClick()
        compose.onNodeWithTag("annotation_add").performClick()
        compose.waitUntil(10_000) { controller.annotations.state.value.window != null }
        val selection = requireNotNull(controller.annotations.state.value.window)
        compose.onNodeWithTag("annotation_selection").performSemanticsAction(SemanticsActions.SetSelection) { assertTrue(it(0,20,false)) }
        compose.onNodeWithTag("annotation_note").performScrollTo().performTextInput("강제 종료 후 메모")
        compose.onNodeWithTag("annotation_save").performClick()
        compose.waitUntil(10_000) { controller.annotations.state.value.let { it.ready && it.savedVersion == 1L } }
        val annotation = controller.annotations.state.value.entries.single()
        assertEquals(expected,annotation.quote.start)
        assertEquals(selection.text.substring(0,20),annotation.quote.text)
        assertEquals(committed,saved(controller.book))
        compose.onNodeWithTag("annotations_close").performClick()
        ReaderFixtureScreenshot.capture("txt-reader-generated-host.png")
        val properties = Properties().apply {
            setProperty("bookId", controller.book.id)
            setProperty("revision", committed.contentRevision)
            setProperty("utf16Offset", offset(committed).toString())
            setProperty("sequence", committed.writerSequence.toString())
            setProperty("epoch", committed.writerSessionEpoch.toString())
            setProperty("updatedAt", committed.updatedAt.toString())
            setProperty("createdByThisHostFlow", (controller.book.id !in initialIds).toString())
            setProperty("tocChangeId", tocEdit.changeId)
            setProperty("annotationId",annotation.id)
            setProperty("annotationChangeId",annotation.changeId)
            setProperty("annotationQuote",annotation.quote.text)
        }
        // Proof is written only after the actual Room commit is observed.
        java.io.FileOutputStream(proof).use { output ->
            properties.store(output, "Generated fixture committed TXT anchor")
            output.fd.sync()
        }
        assertTrue(proof.isFile)
    }

    @Test fun verifyColdLibraryContinue() {
        assertTrue("Host prepare stage must commit its fixture first", proof.isFile)
        val properties = Properties().apply { proof.inputStream().use(::load) }
        waitFor("library_content")
        compose.onNodeWithTag("tab_LIBRARY").assertIsDisplayed()
        compose.onNodeWithTag("txt_reader").assertDoesNotExist()
        val expectedOffset = properties.getProperty("utf16Offset").toLong()
        val bookId = properties.getProperty("bookId")
        val revision = properties.getProperty("revision")
        val before = saved(bookId, revision)
        assertNotNull(before)
        assertEquals(expectedOffset, offset(requireNotNull(before)))
        assertEquals(properties.getProperty("sequence").toLong(), before.writerSequence)
        assertEquals(properties.getProperty("epoch").toLong(), before.writerSessionEpoch)
        assertEquals(properties.getProperty("updatedAt").toLong(), before.updatedAt)
        compose.onNodeWithTag("continue_reading").performClick()
        waitFor("reader_ready")
        assertEquals(bookId, reader().book.id)
        assertEquals(expectedOffset, reader().state.value.targetOffset)
        assertEquals(before, saved(bookId, revision))
        compose.readerControl("reader_toc").performClick()
        compose.waitUntil(10_000) { reader().toc.state.value.ready }
        val tocEdit = reader().toc.state.value.edits.single()
        assertEquals(expectedOffset, tocEdit.offset)
        assertEquals("강제 종료 후 유지할 목차", tocEdit.title)
        assertEquals(properties.getProperty("tocChangeId"), tocEdit.changeId)
        compose.onNodeWithTag("toc_close").performClick()
        compose.waitUntil(10_000) { reader().annotations.state.value.ready }
        val annotation = reader().annotations.state.value.entries.single()
        assertEquals(properties.getProperty("annotationId"),annotation.id)
        assertEquals(properties.getProperty("annotationChangeId"),annotation.changeId)
        assertEquals(properties.getProperty("annotationQuote"),annotation.quote.text)
        assertEquals("강제 종료 후 메모",annotation.note)
        assertEquals(expectedOffset,annotation.quote.start)
        assertEquals(expectedOffset+20,annotation.quote.end)
        assertEquals(before, saved(bookId, revision))
        compose.activityRule.scenario.close()
        if (properties.getProperty("createdByThisHostFlow") == "true") {
            runBlocking { withContext(Dispatchers.IO) {
                assertEquals(DeleteResult.Deleted, AndroidBookManagement(target).delete(bookId))
            } }
        }
        proof.delete() // Fixture-only cleanup; any book that existed before the host flow is preserved.
    }

    private fun saved(book: Book) = saved(book.id, requireNotNull(book.currentRevision))
    private fun saved(bookId: String, revision: String): ReadingProgress? = runBlocking {
        withContext(Dispatchers.IO) {
            when (val read = RoomProgressRepository(observerDatabase).loadProgress(bookId, revision)) {
                is ProgressReadResult.Found -> read.progress
                ProgressReadResult.Missing -> null
                is ProgressReadResult.Error -> fixtureProgressReadFailed(observerDatabase, bookId, revision, read)
            }
        }
    }
    private fun offset(progress: ReadingProgress) = (progress.locator as TxtLocator).payload.utf16Offset
    private fun reader(): TxtReaderController {
        var result: TxtReaderController? = null
        compose.activityRule.scenario.onActivity {
            result = ViewModelProvider(it)[AppViewModel::class.java].state.value.reader
        }
        return requireNotNull(result)
    }
    private fun waitFor(tag: String) {
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithTag(tag).assertIsDisplayed()
    }
}
