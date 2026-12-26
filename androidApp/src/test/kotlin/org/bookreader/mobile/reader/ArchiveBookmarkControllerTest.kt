package org.bookreader.mobile.reader

import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bookreader.mobile.comic.ComicManifest
import org.bookreader.mobile.comic.ComicReaderController
import org.bookreader.mobile.comic.addBookmark as addComicBookmark
import org.bookreader.mobile.epub.ArchiveBookmarkAccess
import org.bookreader.mobile.epub.EpubReaderController
import org.bookreader.mobile.epub.addBookmark as addEpubBookmark
import org.bookreader.mobile.locator.*
import org.bookreader.mobile.model.Book
import org.bookreader.mobile.model.BookFormat
import org.bookreader.mobile.repository.*
import org.bookreader.mobile.settings.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveBookmarkControllerTest {
    private val epubLocator = EpubLocator("rev", EpubLocatorPayload(locator = buildJsonObject {
        put("href", "one.xhtml")
        put("type", "application/xhtml+xml")
    }))
    private val comicLocator = ComicLocator("rev", ComicLocatorPayload("b.png", imageIndexHint = 0))

    private object Progress : ReaderProgressAccess {
        override suspend fun load(bookId: String, revision: String) = ProgressReadResult.Missing
        override suspend fun startReadySession(bookId: String, revision: String, restoredLocator: ContentLocator?) =
            ReadySessionResult.Ready(ProgressSession(bookId, revision, 1))
        override suspend fun save(event: ProgressWriteEvent): ProgressWriteResult = error("Unexpected progress write")
        override suspend fun flush() = Unit
    }

    private object Settings : ReaderSettingsAccess {
        override suspend fun load(bookId: String) = ReaderSettingsRead.Error
        override suspend fun save(expected: LoadedReaderSettings, global: ReaderSettings, book: BookReaderPreferences):
            ReaderSettingsWrite = error("Unexpected settings write")
    }

    private class Store : ArchiveBookmarkAccess {
        val requests = mutableListOf<BookmarkCursor?>()
        val saved = mutableListOf<Pair<ContentLocator, String?>>()
        var read: suspend (BookmarkCursor?) -> BookmarkReadResult = { BookmarkReadResult.Error }
        var deletes = 0
        override suspend fun load(bookId: String, revision: String, cursor: BookmarkCursor?): BookmarkReadResult {
            requests.add(cursor)
            return read(cursor)
        }
        override suspend fun add(id: String, session: ProgressSession, locator: ContentLocator, label: String?, now: Long): BookmarkWriteResult {
            saved.add(locator to label)
            return BookmarkWriteResult.COMMITTED
        }
        override suspend fun delete(bookId: String, id: String): BookmarkWriteResult {
            deletes++
            throw java.io.IOException("fixture")
        }
    }

    private class Reader(
        val load: (Boolean) -> Unit, val delete: (String) -> Unit, val close: suspend () -> Unit,
        val rows: () -> List<Bookmark>, val cursor: () -> BookmarkCursor?, val failed: () -> Boolean,
    )

    // Keep source verification suspended so neither Android decoder nor WebView is needed.
    private suspend fun TestScope.eachReader(test: suspend (Reader, Store, ContentLocator) -> Unit) {
        for (format in listOf(BookFormat.EPUB, BookFormat.COMIC)) {
            val store = Store()
            val book = Book("book", format, "Fixture", "fixture", "books/book/original",
                "a".repeat(64), 1, 1, 1, 1, currentRevision = "rev")
            val file = File("fixture")
            val reader = if (format == BookFormat.EPUB) {
                val owner = EpubReaderController(book, file, { awaitCancellation() }, Progress, this, Settings, store)
                Reader(owner::loadBookmarks, owner::deleteBookmark, owner::close,
                    { owner.state.value.bookmarks }, { owner.state.value.bookmarkCursor }, { owner.state.value.bookmarkError })
            } else {
                val owner = ComicReaderController(book, file, File("cache"), { awaitCancellation() }, Progress, this, Settings, store)
                Reader(owner::loadBookmarks, owner::deleteBookmark, owner::close,
                    { owner.state.value.bookmarks }, { owner.state.value.bookmarkCursor }, { owner.state.value.bookmarkError })
            }
            try {
                runCurrent()
                test(reader, store, if (format == BookFormat.EPUB) epubLocator else comicLocator)
            } finally {
                reader.close()
            }
        }
    }

    @Test fun pagesAccumulateInOrderAndStopAtOneThousand() = runTest {
        eachReader { reader, store, locator ->
            val rows = List(1001) { Bookmark("id-$it", "book", locator, null, 2000L - it, 2000L - it) }
            store.read = { cursor ->
                val start = if (cursor == null) 0 else rows.indexOfFirst { it.id == cursor.id } + 1
                // Deliver one extra item on the final page to exercise truncation as well as the guard.
                val page = rows.drop(start).take(if (start == 950) 51 else 50)
                BookmarkReadResult.Ready(page, BookmarkCursor(page.last().createdAt, page.last().id))
            }
            repeat(20) { index ->
                reader.load(index > 0)
                runCurrent()
                assertEquals(rows.take((index + 1) * 50), reader.rows())
            }
            assertNull(reader.cursor())
            reader.load(true)
            runCurrent()
            assertEquals(20, store.requests.size)
            reader.load(false)
            runCurrent()
            assertEquals(rows.take(50), reader.rows())
        }
    }

    @Test fun latePageCannotOverwriteRefreshAndErrorsPreserveRows() = runTest {
        eachReader { reader, store, locator ->
            val gate = CompletableDeferred<Unit>()
            val old = Bookmark("old", "book", locator, null, 1, 1)
            val latest = old.copy(id = "latest")
            val next = BookmarkCursor(1, old.id)
            store.read = { BookmarkReadResult.Ready(listOf(old), next) }
            reader.load(false)
            runCurrent()
            var cancelled = false
            store.read = { cursor ->
                assertEquals(next, cursor)
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    cancelled = true
                    // Model a slow store that still returns its previous page after cancellation.
                    withContext(NonCancellable) {
                        gate.await()
                        BookmarkReadResult.Ready(listOf(old), next)
                    }
                }
            }
            try {
                reader.load(true)
                runCurrent()
                store.read = { BookmarkReadResult.Ready(listOf(latest), null) }
                reader.load(false)
                runCurrent()
                assertTrue(cancelled)
                assertEquals(listOf(latest), reader.rows())
            } finally {
                gate.complete(Unit)
            }
            runCurrent()
            assertEquals(listOf(latest), reader.rows())
            assertFalse(reader.failed())
            store.read = { throw java.io.IOException("fixture") }
            reader.load(false)
            runCurrent()
            assertTrue(reader.failed())
            assertEquals(listOf(latest), reader.rows())
            store.read = { BookmarkReadResult.Ready(listOf(latest), null) }
            reader.load(false)
            runCurrent()
            assertFalse(reader.failed())
            reader.delete(latest.id)
            runCurrent()
            assertTrue(reader.failed())
            assertEquals(listOf(latest), reader.rows())
        }
    }

    @Test fun closeWaitsForLoadCancellationAndRejectsNewRequests() = runTest {
        eachReader { reader, store, _ ->
            val release = CompletableDeferred<Unit>()
            var cancelled = false
            store.read = {
                try { awaitCancellation() } finally {
                    cancelled = true
                    withContext(NonCancellable) { release.await() }
                }
            }
            reader.load(false)
            runCurrent()
            val closing = launch { reader.close() }
            try {
                runCurrent()
                assertTrue(cancelled)
                assertFalse(closing.isCompleted)
            } finally {
                release.complete(Unit)
            }
            closing.join()
            reader.load(false)
            reader.delete("id")
            runCurrent()
            assertEquals(1, store.requests.size)
            assertEquals(0, store.deletes)
            assertFalse(reader.failed())
        }
    }

    @Test fun addBookmarkSendsLabelsForTheSavedLocator() = runTest {
        val store = Store()
        val session = ProgressSession("book", "rev", 1)
        store.addEpubBookmark(session, epubLocator, " Chapter\nOne ", 7, 80, .25)
        store.addEpubBookmark(session, epubLocator, null, null, null, .25)
        val manifest = ComicManifest("a".repeat(64), listOf("a.png", "b.png", "c.png"), false)
        store.addComicBookmark(session, comicLocator, manifest, fallbackIndex = 0)
        val missing = ComicLocator("rev", ComicLocatorPayload("missing.png"))
        store.addComicBookmark(session, missing, manifest, fallbackIndex = 2)
        assertEquals(listOf(epubLocator, epubLocator, comicLocator, missing), store.saved.map { it.first })
        assertEquals(listOf("Chapter One · 7 / 80쪽", "25%", "2 / 3", "3 / 3"), store.saved.map { it.second })
    }
}
