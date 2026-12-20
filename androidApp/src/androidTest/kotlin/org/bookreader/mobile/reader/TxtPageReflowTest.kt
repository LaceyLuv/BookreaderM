package org.bookreader.mobile.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.bookreader.mobile.locator.ContentLocator
import org.bookreader.mobile.model.Book
import org.bookreader.mobile.model.BookFormat
import org.bookreader.mobile.repository.DatabaseFailureDiagnostic
import org.bookreader.mobile.repository.ProgressReadResult
import org.bookreader.mobile.repository.ProgressSession
import org.bookreader.mobile.repository.ProgressWriteEvent
import org.bookreader.mobile.repository.ProgressWriteResult
import org.bookreader.mobile.repository.ReadySessionResult
import org.bookreader.mobile.settings.ReaderTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Verifies TxtPageContent never deadlocks in REFLOWING on sub-line viewport changes or color switches. */
class TxtPageReflowTest {
    @get:Rule val compose = createComposeRule()

    @Test fun subLineViewportChangeAndThemeToggleNeverDeadlockReflow() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "txt-page-reflow-test-${System.nanoTime()}").apply { mkdirs() }
        val file = File(dir, "fixture.txt")
        val bytes = (1..200).joinToString("\n") { "제${it}행 본문 테스트 문장입니다. 가나다라마바사." }.toByteArray()
        file.writeBytes(bytes)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val book = Book(
            id = "reflow-fixture",
            format = BookFormat.TXT,
            title = "Reflow Fixture",
            originalDisplayName = "reflow.txt",
            managedRelativePath = "books/reflow-fixture/original",
            sourceSha256 = hash,
            sourceByteSize = bytes.size.toLong(),
            addedAt = 1L,
            createdAt = 1L,
            updatedAt = 1L,
            lastReadAt = 1L,
            currentRevision = "revision-$hash",
            encodingId = "utf-8",
            normalizationVersion = 1,
        )
        val progress = object : ReaderProgressAccess {
            override fun lastDatabaseFailure(): DatabaseFailureDiagnostic? = null
            override suspend fun load(bookId: String, revision: String) = ProgressReadResult.Missing
            override suspend fun startReadySession(bookId: String, revision: String, restoredLocator: ContentLocator?) =
                ReadySessionResult.Ready(ProgressSession(bookId, revision, 1L))
            override suspend fun save(event: ProgressWriteEvent) = ProgressWriteResult.Committed
            override suspend fun flush() = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = TxtReaderController(book, file, File(dir, "cache"), progress, scope)
        var boxHeight by mutableStateOf(420.dp)
        var theme by mutableStateOf(ReaderTheme.LIGHT)
        try {
            compose.setContent {
                MaterialTheme {
                    val state = controller.state.collectAsStateWithLifecycle().value
                    val style = TextStyle(
                        color = theme.inkColor(),
                        fontSize = 18.sp,
                        lineHeight = (18f * 1.6f).sp,
                        letterSpacing = 0f.em,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineBreak = LineBreak.Simple,
                        hyphens = Hyphens.None,
                    )
                    Box(Modifier.width(320.dp).height(boxHeight)) {
                        if (state.cache.knownLength && state.cache.committedLength > 0L) {
                            TxtPageContent(
                                controller = controller,
                                state = state,
                                style = style,
                                backgroundColor = theme.paperColor(),
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
            compose.waitUntil(15_000) { controller.state.value.phase == TxtReaderPhase.READY }
            val readyGen = controller.state.value.restoreGeneration

            // Theme color change alone must not trigger reflow or bump restoreGeneration.
            compose.runOnIdle { theme = ReaderTheme.DARK }
            compose.waitForIdle()
            assertEquals(TxtReaderPhase.READY, controller.state.value.phase)
            assertEquals(readyGen, controller.state.value.restoreGeneration)

            // Sub-line viewport height changes (4dp < 1 line height) keep identical measured page text
            // and must always finish REFLOWING cleanly back to READY instead of deadlocking.
            compose.runOnIdle { boxHeight = 416.dp }
            compose.waitUntil(10_000) {
                controller.state.value.let { it.restoreGeneration > readyGen && it.phase == TxtReaderPhase.READY }
            }
            val afterShrink = controller.state.value.restoreGeneration
            assertTrue(afterShrink > readyGen)

            compose.runOnIdle { boxHeight = 420.dp }
            compose.waitUntil(10_000) {
                controller.state.value.let { it.restoreGeneration > afterShrink && it.phase == TxtReaderPhase.READY }
            }
            assertEquals(TxtReaderPhase.READY, controller.state.value.phase)
            assertEquals(0L, controller.state.value.targetOffset)
        } finally {
            runBlocking { controller.close() }
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
