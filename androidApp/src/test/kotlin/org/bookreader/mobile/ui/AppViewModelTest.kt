package org.bookreader.mobile.ui

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.bookreader.mobile.importing.*
import org.bookreader.mobile.model.Book
import org.bookreader.mobile.model.BookAvailability
import org.bookreader.mobile.model.BookFormat
import org.bookreader.mobile.repository.BookRepository
import org.bookreader.mobile.repository.LibraryErrorCode
import org.bookreader.mobile.repository.LibraryState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val ownedModels = ViewModelStore()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        ownedModels.clear()
        Dispatchers.resetMain()
    }

    @Test fun workerImportProgressIsPublishedOnMainWithoutMovingIoWork() = runTest(dispatcher) {
        val mainThread = Thread.currentThread()
        val workerThread = CompletableDeferred<Thread>()
        val progress = ImportProgress(ImportPhase.VALIDATING, 128, 128)
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val service = object : BookManagement by MemoryManagement() {
                override suspend fun recover() = listOf(ImportResult.EncodingRequired("job-thread", "imports/thread.part", "fixture.txt"))
                override suspend fun selectEncoding(jobId: String, encodingId: String,
                    onProgress: suspend (ImportProgress) -> Unit): ImportResult {
                    workerThread.complete(Thread.currentThread())
                    onProgress(progress)
                    return ImportResult.Failure(ImportErrorCode.INVALID_TEXT)
                }
            }
            val model = AppViewModel(LibrarySessionFactory { LibrarySession(repository { LibraryState.Empty }) {} },
                MemoryThemes(), worker, service)
            own(model)
            val modelJob = model.viewModelScope.coroutineContext.job
            try {
                model.state.first { it.importing is ImportUiState.SelectEncoding }
                // Inline observers expose the publisher thread, as Compose's test interceptor can.
                val publisher = backgroundScope.async(Dispatchers.Unconfined) {
                    model.state.first { (it.importing as? ImportUiState.Working)?.progress == progress }
                    Thread.currentThread()
                }
                model.selectImportEncoding("utf-8")
                val observedThread = publisher.await()
                model.state.first { it.importing is ImportUiState.Error }
                assertFalse(mainThread === workerThread.await())
                assertTrue("Progress must be published on Main", mainThread === observedThread)
                assertEquals(ImportPhase.VALIDATING, (model.state.value.importing as ImportUiState.Error).phase)
            } finally {
                // Keep the worker available until init and import children finish cancelling.
                ownedModels.clear()
                modelJob.join()
            }
        }
    }

    @Test fun newModelStartsAtLibraryAndLoadingUntilQueryCompletes() = runTest(dispatcher) {
        val query = CompletableDeferred<LibraryState>()
        val themes = MemoryThemes(ThemeMode.DARK)
        val model = model(themes) { query.await() }
        assertEquals(AppTab.LIBRARY, model.state.value.tab)
        assertEquals(LibraryState.Loading, model.state.value.library)
        runCurrent()
        assertEquals(LibraryState.Loading, model.state.value.library)
        query.complete(LibraryState.Empty)
        advanceUntilIdle()
        assertEquals(LibraryState.Empty, model.state.value.library)
        assertEquals(ThemeMode.DARK, model.state.value.theme)
        assertTrue(themes.writes.isEmpty())
    }

    @Test fun readFailureRemainsErrorAndRetryCanLoadEmpty() = runTest(dispatcher) {
        var attempts = 0
        var closes = 0
        val model = model(onClose = { closes++ }) {
            attempts++
            if (attempts == 1) throw IllegalStateException("private database path")
            LibraryState.Empty
        }
        advanceUntilIdle()
        assertEquals(LibraryState.Error(LibraryErrorCode.DATABASE_UNAVAILABLE), model.state.value.library)
        assertEquals(1, closes)
        model.retryLibrary()
        assertEquals(LibraryState.Loading, model.state.value.library)
        advanceUntilIdle()
        assertEquals(LibraryState.Empty, model.state.value.library)
        assertEquals(2, closes)
    }

    @Test fun databaseOpenFailureCanRetryWithoutCrash() = runTest(dispatcher) {
        var opens = 0
        val factory = LibrarySessionFactory {
            opens++
            if (opens == 1) throw IllegalStateException("schema open failed")
            LibrarySession(repository { LibraryState.Empty }) { }
        }
        val model = AppViewModel(factory, MemoryThemes(), dispatcher)
        own(model)
        advanceUntilIdle()
        assertTrue(model.state.value.library is LibraryState.Error)
        model.retryLibrary()
        advanceUntilIdle()
        assertEquals(LibraryState.Empty, model.state.value.library)
        assertEquals(2, opens)
    }

    @Test fun invalidRecordErrorFromRepositoryIsPreserved() = runTest(dispatcher) {
        val failure = LibraryState.Error(LibraryErrorCode.INVALID_RECORD)
        val model = model { failure }
        advanceUntilIdle()
        assertEquals(failure, model.state.value.library)
    }

    @Test fun clearingViewModelCancelsQueryAndClosesOwnedDatabase() = runTest(dispatcher) {
        var closes = 0
        model(onClose = { closes++ }) { awaitCancellation() }
        runCurrent()
        assertEquals(0, closes)
        ownedModels.clear()
        advanceUntilIdle()
        assertEquals(1, closes)
    }

    @Test fun tabsAndQueryPersistWithinModelButNewModelStartsInLibrary() = runTest(dispatcher) {
        val model = model { LibraryState.Empty }
        advanceUntilIdle()
        model.selectTab(AppTab.SEARCH)
        model.updateQuery("literal_%")
        model.selectTab(AppTab.SETTINGS)
        model.selectTab(AppTab.SEARCH)
        assertEquals("literal_%", model.state.value.query)
        assertEquals(AppTab.SEARCH, model.state.value.tab)
        val newProcessModel = model { LibraryState.Empty }
        assertEquals(AppTab.LIBRARY, newProcessModel.state.value.tab)
        assertEquals("", newProcessModel.state.value.query)
        advanceUntilIdle()
    }

    @Test fun failedThemeReadUsesDisplayDefaultWithoutWritingUntilUserSelects() = runTest(dispatcher) {
        val themes = MemoryThemes().apply { readFailure = true }
        val model = model(themes) { LibraryState.Empty }
        advanceUntilIdle()
        assertTrue(model.state.value.themeError)
        assertEquals(ThemeMode.SYSTEM, model.state.value.theme)
        assertTrue(themes.writes.isEmpty())
        model.selectTheme(ThemeMode.DARK)
        advanceUntilIdle()
        assertEquals(listOf(ThemeMode.DARK), themes.writes)
        assertEquals(ThemeMode.DARK, model.state.value.theme)
        assertFalse(model.state.value.themeError)
    }

    @Test fun failedThemeCommitPreservesPreviousDisplayAndReportsError() = runTest(dispatcher) {
        val themes = MemoryThemes(ThemeMode.LIGHT).apply { writeFailure = true }
        val model = model(themes) { LibraryState.Empty }
        advanceUntilIdle()
        model.selectTheme(ThemeMode.DARK)
        advanceUntilIdle()
        assertEquals(ThemeMode.LIGHT, model.state.value.theme)
        assertTrue(model.state.value.themeError)
    }

    @Test fun deleteMarksBeforeStoppingReaderAndRejectsAlreadyQueuedReopen() = runTest(dispatcher) {
        val fixture = importBook()
        val events = mutableListOf<String>()
        val enteredDelete = CompletableDeferred<Unit>()
        val permitStop = CompletableDeferred<Unit>()
        val permitRemove = CompletableDeferred<Unit>()
        var removed = false
        var factoryCalls = 0
        val management = MemoryManagement().apply {
            deleteAction = { stopReading ->
                events += "tombstone"
                enteredDelete.complete(Unit)
                permitStop.await()
                stopReading()
                events += "stopped"
                permitRemove.await()
                removed = true
                events += "removed"
                DeleteResult.Deleted
            }
        }
        val directory = java.nio.file.Files.createTempDirectory("delete-reader-race").toFile()
        val progress = object : org.bookreader.mobile.reader.ReaderProgressAccess {
            override suspend fun load(bookId: String, revision: String): org.bookreader.mobile.repository.ProgressReadResult = awaitCancellation()
            override suspend fun startReadySession(bookId: String, revision: String, restoredLocator: org.bookreader.mobile.locator.ContentLocator?): org.bookreader.mobile.repository.ReadySessionResult = error("Not restored")
            override suspend fun save(event: org.bookreader.mobile.repository.ProgressWriteEvent): org.bookreader.mobile.repository.ProgressWriteResult = error("Not ready")
            override suspend fun flush() { events += "flush" }
        }
        val model = AppViewModel(LibrarySessionFactory {
            LibrarySession(repository { if (removed) LibraryState.Empty else LibraryState.Content(listOf(fixture)) }) {}
        }, MemoryThemes(), dispatcher, management, readerFactory = { book, scope ->
            factoryCalls++
            org.bookreader.mobile.reader.TxtReaderController(book, java.io.File(directory, "original"), directory, progress, scope)
        }).also(::own)
        try {
            advanceUntilIdle()
            model.openBook(fixture)
            runCurrent()
            assertEquals(1, factoryCalls)
            assertTrue(model.state.value.reader != null)
            // Queue a stale library tap first, then synchronously start deletion before it executes.
            model.openBook(fixture)
            model.requestDelete(fixture)
            model.confirmDelete()
            runCurrent()
            assertTrue(enteredDelete.isCompleted)
            assertEquals(listOf("tombstone"), events)
            assertEquals(1, factoryCalls)
            model.openBook(fixture)
            runCurrent()
            assertEquals(1, factoryCalls)
            permitStop.complete(Unit)
            runCurrent()
            assertEquals(listOf("tombstone", "flush", "stopped"), events)
            assertEquals(null, model.state.value.reader)
            permitRemove.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("tombstone", "flush", "stopped", "removed"), events)
            assertEquals(LibraryState.Empty, model.state.value.library)
        } finally { directory.deleteRecursively() }
    }

    @Test fun readerFactoryFailureShowsRecoverableErrorAndKeepsLibrary() = runTest(dispatcher) {
        val fixture = importBook()
        val expected = LibraryState.Content(listOf(fixture))
        val model = AppViewModel(LibrarySessionFactory { LibrarySession(repository { expected }) {} },
            MemoryThemes(), dispatcher, readerFactory = { _, _ -> error("Reader cannot open") }).also(::own)
        advanceUntilIdle()
        model.openBook(fixture)
        advanceUntilIdle()
        assertEquals(null, model.state.value.reader)
        assertEquals(expected, model.state.value.library)
        assertTrue(model.state.value.importing is ImportUiState.Error)
    }

    @Test fun recoveredEncodingChoiceResumesPrivateJobAndRefreshesLibraryAfterCommit() = runTest(dispatcher) {
        val fixture = importBook()
        var loaded = 0
        val management = MemoryManagement().apply {
            recovered = listOf(ImportResult.EncodingRequired("job-1", "imports/job-1.part", "legacy.txt"))
            selectedResult = ImportResult.Success(fixture, duplicate = false)
        }
        val model = AppViewModel(LibrarySessionFactory {
            LibrarySession(repository { loaded++; if (management.selections.isEmpty()) LibraryState.Empty else LibraryState.Content(listOf(fixture)) }) {}
        }, MemoryThemes(), dispatcher, management).also(::own)
        advanceUntilIdle()
        assertEquals("job-1", (model.state.value.importing as ImportUiState.SelectEncoding).jobId)
        model.selectImportEncoding("euc-kr")
        advanceUntilIdle()
        assertEquals(listOf("job-1" to "euc-kr"), management.selections)
        assertTrue(model.state.value.importing is ImportUiState.Complete)
        assertEquals(LibraryState.Content(listOf(fixture)), model.state.value.library)
        assertEquals(0, management.sourceImports)
        assertEquals(2, loaded)
    }

    @Test fun cancelEncodingDatabaseFailureKeepsPendingJobAndShowsErrorWithoutCrashing() = runTest(dispatcher) {
        val management = MemoryManagement().apply {
            recovered = listOf(ImportResult.EncodingRequired("job-1", "imports/job-1.part", "legacy.txt"))
            cancelFails = true
        }
        val model = AppViewModel(LibrarySessionFactory { LibrarySession(repository { LibraryState.Empty }) {} },
            MemoryThemes(), dispatcher, management).also(::own)
        advanceUntilIdle()
        model.cancelImport()
        advanceUntilIdle()
        assertTrue(model.state.value.importing is ImportUiState.SelectEncoding)
        assertTrue(model.state.value.notice != null)
        model.rejectDocument()
        assertTrue(model.state.value.importing is ImportUiState.SelectEncoding)
    }

    @Test fun deleteDatabaseFailurePreservesLibraryAndShowsError() = runTest(dispatcher) {
        val fixture = importBook()
        val management = MemoryManagement().apply { deleteFails = true }
        val expected = LibraryState.Content(listOf(fixture))
        val model = AppViewModel(LibrarySessionFactory { LibrarySession(repository { expected }) {} },
            MemoryThemes(), dispatcher, management).also(::own)
        advanceUntilIdle()
        model.requestDelete(fixture)
        model.confirmDelete()
        advanceUntilIdle()
        assertEquals(expected, model.state.value.library)
        assertTrue(model.state.value.importing is ImportUiState.Error)
    }

    @Test fun unavailableBooksExplainTheReasonWithoutOpeningOrChangingLibrary() = runTest(dispatcher) {
        val reasons = mapOf(BookAvailability.MISSING to "파일을 찾을 수 없습니다",
            BookAvailability.CORRUPT to "파일을 읽을 수 없습니다",
            BookAvailability.UNSUPPORTED to "지원하지 않는 책",
            BookAvailability.DELETING to "삭제 중")
        for ((availability, reason) in reasons) {
            val book = importBook().copy(availability = availability)
            val expected = LibraryState.Content(listOf(book))
            var calls = 0
            val model = AppViewModel(LibrarySessionFactory { LibrarySession(repository { expected }) {} },
                MemoryThemes(), dispatcher, readerFactory = { _, _ -> calls++; error("Must not open") }).also(::own)
            advanceUntilIdle()
            model.openBook(book)
            advanceUntilIdle()
            assertEquals(0, calls)
            assertEquals(expected, model.state.value.library)
            assertTrue("Expected an actionable reason for $availability", model.state.value.notice.orEmpty().contains(reason))
            assertEquals(null, model.state.value.reader)
            model.dismissNotice()
            assertEquals(null, model.state.value.notice)
        }
    }

    @Test fun missingReaderReportsAnErrorForEveryFormatWithoutMutatingTheBook() = runTest(dispatcher) {
        for (format in BookFormat.entries) {
            val book = importBook().copy(format = format)
            val expected = LibraryState.Content(listOf(book))
            val model = model { expected }
            advanceUntilIdle()
            model.openBook(book)
            advanceUntilIdle()
            assertTrue(model.state.value.notice.orEmpty().contains("읽기 화면"))
            assertEquals(expected, model.state.value.library)
        }
    }

    @Test fun firstLaunchOnboardingAdvancesTwoStepsPreservesExistingGlobalSettingsAndDoesNotReappear() = runTest(dispatcher) {
        val onboarding = MemoryOnboardingStore(completed = false)
        val existing = org.bookreader.mobile.settings.ReaderSettings(
            font = org.bookreader.mobile.settings.ReaderFont.NANUM_MYEONGJO,
            fontSizeSp = 22f,
            theme = org.bookreader.mobile.settings.ReaderTheme.SEPIA,
        )
        val globalAccess = MemoryGlobalReaderSettings(existing)
        val model = AppViewModel(
            LibrarySessionFactory { LibrarySession(repository { LibraryState.Empty }) {} },
            MemoryThemes(),
            dispatcher,
            onboardingStore = onboarding,
            globalReaderSettings = globalAccess,
        ).also(::own)

        advanceUntilIdle()
        val step1 = requireNotNull(model.state.value.onboarding)
        assertEquals(OnboardingStep.READING_MODE, step1.step)
        assertEquals(org.bookreader.mobile.settings.TxtReadingMode.SCROLL, step1.readingMode)
        assertEquals(org.bookreader.mobile.settings.ReaderSettingsGesture.DOUBLE_TAP, step1.settingsGesture)

        model.selectOnboardingReadingMode(org.bookreader.mobile.settings.TxtReadingMode.PAGES)
        model.advanceOnboardingStep()
        assertEquals(OnboardingStep.SETTINGS_GESTURE, model.state.value.onboarding?.step)

        model.backOnboardingStep()
        assertEquals(OnboardingStep.READING_MODE, model.state.value.onboarding?.step)
        assertEquals(org.bookreader.mobile.settings.TxtReadingMode.PAGES, model.state.value.onboarding?.readingMode)

        model.advanceOnboardingStep()
        model.selectOnboardingSettingsGesture(org.bookreader.mobile.settings.ReaderSettingsGesture.LONG_PRESS)
        model.completeOnboarding()
        advanceUntilIdle()

        assertEquals(null, model.state.value.onboarding)
        assertTrue(onboarding.completed)
        val expectedSaved = existing.copy(
            readingMode = org.bookreader.mobile.settings.TxtReadingMode.PAGES,
            settingsGesture = org.bookreader.mobile.settings.ReaderSettingsGesture.LONG_PRESS,
        )
        assertEquals(expectedSaved, globalAccess.stored)
        assertEquals(expectedSaved, model.state.value.globalReaderSettings)

        // A new process after completion starts directly at Library without onboarding.
        val nextProcess = AppViewModel(
            LibrarySessionFactory { LibrarySession(repository { LibraryState.Empty }) {} },
            MemoryThemes(),
            dispatcher,
            onboardingStore = onboarding,
            globalReaderSettings = globalAccess,
        ).also(::own)
        advanceUntilIdle()
        assertEquals(AppTab.LIBRARY, nextProcess.state.value.tab)
        assertEquals(null, nextProcess.state.value.onboarding)
        assertEquals(expectedSaved, nextProcess.state.value.globalReaderSettings)
    }

    @Test fun onboardingFailureFailsClosedWithoutMarkingCompletedOrOverwritingSettings() = runTest(dispatcher) {
        val onboarding = MemoryOnboardingStore(completed = false)
        val original = org.bookreader.mobile.settings.ReaderSettings(fontSizeSp = 24f)
        val globalAccess = MemoryGlobalReaderSettings(original).apply { saveResult = org.bookreader.mobile.settings.ReaderSettingsWrite.ERROR }
        val model = AppViewModel(
            LibrarySessionFactory { LibrarySession(repository { LibraryState.Empty }) {} },
            MemoryThemes(),
            dispatcher,
            onboardingStore = onboarding,
            globalReaderSettings = globalAccess,
        ).also(::own)

        advanceUntilIdle()
        model.selectOnboardingReadingMode(org.bookreader.mobile.settings.TxtReadingMode.PAGES)
        model.advanceOnboardingStep()
        model.selectOnboardingSettingsGesture(org.bookreader.mobile.settings.ReaderSettingsGesture.LONG_PRESS)
        model.completeOnboarding()
        advanceUntilIdle()

        assertFalse(onboarding.completed)
        assertEquals(original, globalAccess.stored)
        assertTrue(model.state.value.onboarding?.error != null)
        assertTrue(model.state.value.globalReaderSettingsError)

        // Once persistence recovers, retrying completion succeeds without losing the selections.
        globalAccess.saveResult = org.bookreader.mobile.settings.ReaderSettingsWrite.SAVED
        model.completeOnboarding()
        advanceUntilIdle()

        assertTrue(onboarding.completed)
        assertEquals(null, model.state.value.onboarding)
        assertFalse(model.state.value.globalReaderSettingsError)
        assertEquals(org.bookreader.mobile.settings.TxtReadingMode.PAGES, globalAccess.stored.readingMode)
        assertEquals(org.bookreader.mobile.settings.ReaderSettingsGesture.LONG_PRESS, globalAccess.stored.settingsGesture)
    }

    @Test fun settingsTabGlobalReaderUpdatesPersistAndPreserveOtherFields() = runTest(dispatcher) {
        val onboarding = MemoryOnboardingStore(completed = true)
        val initial = org.bookreader.mobile.settings.ReaderSettings(
            theme = org.bookreader.mobile.settings.ReaderTheme.DARK,
            fontSizeSp = 20f,
        )
        val globalAccess = MemoryGlobalReaderSettings(initial)
        val model = AppViewModel(
            LibrarySessionFactory { LibrarySession(repository { LibraryState.Empty }) {} },
            MemoryThemes(),
            dispatcher,
            onboardingStore = onboarding,
            globalReaderSettings = globalAccess,
        ).also(::own)

        advanceUntilIdle()
        assertEquals(null, model.state.value.onboarding)

        model.updateGlobalReadingMode(org.bookreader.mobile.settings.TxtReadingMode.PAGES)
        advanceUntilIdle()
        assertEquals(org.bookreader.mobile.settings.TxtReadingMode.PAGES, globalAccess.stored.readingMode)
        assertEquals(20f, globalAccess.stored.fontSizeSp)

        model.updateGlobalSettingsGesture(org.bookreader.mobile.settings.ReaderSettingsGesture.LONG_PRESS)
        advanceUntilIdle()
        assertEquals(org.bookreader.mobile.settings.ReaderSettingsGesture.LONG_PRESS, globalAccess.stored.settingsGesture)
        assertEquals(org.bookreader.mobile.settings.ReaderTheme.DARK, globalAccess.stored.theme)
        assertEquals(globalAccess.stored, model.state.value.globalReaderSettings)
    }

    @Test fun epubAndComicSourceUnavailableMarksBookAndRefreshesLibrary() = runTest(dispatcher) {
        val comicBook = Book(
            id = "comic-1", format = BookFormat.COMIC, title = "Comic Fixture",
            originalDisplayName = "comic.cbz", managedRelativePath = "books/comic-1/original",
            sourceSha256 = "b".repeat(64), sourceByteSize = 10, currentRevision = "comic-rev-1",
            addedAt = 1, createdAt = 1, updatedAt = 1,
        )
        val epubBook = Book(
            id = "epub-1", format = BookFormat.EPUB, title = "EPUB Fixture",
            originalDisplayName = "book.epub", managedRelativePath = "books/epub-1/original",
            sourceSha256 = "c".repeat(64), sourceByteSize = 10, currentRevision = "epub-rev-1",
            addedAt = 1, createdAt = 1, updatedAt = 1,
        )
        val management = MemoryManagement()
        var loads = 0
        val noProgress = object : org.bookreader.mobile.reader.ReaderProgressAccess {
            override fun lastDatabaseFailure(): org.bookreader.mobile.repository.DatabaseFailureDiagnostic? = null
            override suspend fun load(bookId: String, revision: String) =
                org.bookreader.mobile.repository.ProgressReadResult.Missing
            override suspend fun startReadySession(
                bookId: String,
                revision: String,
                restoredLocator: org.bookreader.mobile.locator.ContentLocator?,
            ) = org.bookreader.mobile.repository.ReadySessionResult.Ready(
                org.bookreader.mobile.repository.ProgressSession(bookId, revision, 1L),
            )
            override suspend fun save(event: org.bookreader.mobile.repository.ProgressWriteEvent) =
                org.bookreader.mobile.repository.ProgressWriteResult.Committed
            override suspend fun flush() = Unit
        }
        val noSettings = object : org.bookreader.mobile.reader.ReaderSettingsAccess {
            override suspend fun load(bookId: String) = org.bookreader.mobile.settings.ReaderSettingsRead.Error
            override suspend fun save(
                expected: org.bookreader.mobile.settings.LoadedReaderSettings,
                global: org.bookreader.mobile.settings.ReaderSettings,
                book: org.bookreader.mobile.settings.BookReaderPreferences,
            ) = org.bookreader.mobile.settings.ReaderSettingsWrite.ERROR
        }
        val noBookmarks = object : org.bookreader.mobile.epub.ArchiveBookmarkAccess {
            override suspend fun load(
                bookId: String,
                revision: String,
                cursor: org.bookreader.mobile.repository.BookmarkCursor?,
            ) = org.bookreader.mobile.repository.BookmarkReadResult.Error
            override suspend fun add(
                id: String,
                session: org.bookreader.mobile.repository.ProgressSession,
                locator: org.bookreader.mobile.locator.ContentLocator,
                label: String?,
                now: Long,
            ) = org.bookreader.mobile.repository.BookmarkWriteResult.ERROR
            override suspend fun delete(bookId: String, id: String) =
                org.bookreader.mobile.repository.BookmarkWriteResult.ERROR
        }
        val tempRoot = java.nio.file.Files.createTempDirectory("app-vm-archive-availability").toFile()
        var lazyScriptLoads = 0
        try {
            val model = AppViewModel(
                sessions = LibrarySessionFactory {
                    LibrarySession(repository {
                        loads++
                        LibraryState.Content(listOf(comicBook, epubBook))
                    }) {}
                },
                themes = MemoryThemes(),
                ioDispatcher = dispatcher,
                management = management,
                comicFactory = { book, scope ->
                    org.bookreader.mobile.comic.ComicReaderController(
                        book = book,
                        file = java.io.File(tempRoot, "missing.cbz"),
                        cacheDirectory = java.io.File(tempRoot, "comic-cache"),
                        verifySource = {
                            throw org.bookreader.mobile.reader.ArchiveSourceException(
                                BookAvailability.MISSING,
                                "missing comic",
                            )
                        },
                        access = noProgress,
                        parent = scope,
                        settingsAccess = noSettings,
                        bookmarks = noBookmarks,
                    )
                },
                epubFactory = { book, scope ->
                    org.bookreader.mobile.epub.EpubReaderController(
                        book = book,
                        file = java.io.File(tempRoot, "corrupt.epub"),
                        verifySource = {
                            throw org.bookreader.mobile.reader.ArchiveSourceException(
                                BookAvailability.CORRUPT,
                                "corrupt epub",
                            )
                        },
                        access = noProgress,
                        parent = scope,
                        settingsAccess = noSettings,
                        bookmarkAccess = noBookmarks,
                        fontStore = null,
                        loadAnnotationScript = {
                            lazyScriptLoads++
                            ""
                        },
                    )
                },
            ).also(::own)
            advanceUntilIdle()
            val loadsAfterInit = loads

            model.openBook(comicBook)
            advanceUntilIdle()
            assertEquals(listOf(comicBook.id to BookAvailability.MISSING), management.unavailable)
            assertTrue("Expected library refresh after comic MISSING", loads > loadsAfterInit)

            val loadsBeforeEpub = loads
            model.openBook(epubBook)
            advanceUntilIdle()
            assertEquals(
                listOf(comicBook.id to BookAvailability.MISSING, epubBook.id to BookAvailability.CORRUPT),
                management.unavailable,
            )
            assertTrue("Expected library refresh after epub CORRUPT", loads > loadsBeforeEpub)
            assertEquals("Annotation JS script must load lazily, not during openBook", 0, lazyScriptLoads)
        } finally {
            ownedModels.clear()
            tempRoot.deleteRecursively()
        }
    }

    private fun importBook() = Book(id = "book-1", format = BookFormat.TXT, title = "fixture",
        originalDisplayName = "fixture.txt", managedRelativePath = "books/book-1/original",
        sourceSha256 = "a".repeat(64), sourceByteSize = 3, currentRevision = "revision-1",
        addedAt = 1, createdAt = 1, updatedAt = 1)

    private class MemoryManagement : BookManagement {
        var recovered: List<ImportResult> = emptyList()
        var selectedResult: ImportResult = ImportResult.Failure(ImportErrorCode.INVALID_TEXT)
        val selections = mutableListOf<Pair<String, String>>()
        val unavailable = mutableListOf<Pair<String, BookAvailability>>()
        var sourceImports = 0
        var cancelFails = false
        var deleteFails = false
        var deleteAction: (suspend (suspend () -> Unit) -> DeleteResult)? = null
        override suspend fun recover() = recovered
        override suspend fun import(document: IncomingDocument, onProgress: suspend (ImportProgress) -> Unit): ImportResult {
            sourceImports++
            return ImportResult.Failure(ImportErrorCode.SOURCE_UNAVAILABLE)
        }
        override suspend fun selectEncoding(jobId: String, encodingId: String, onProgress: suspend (ImportProgress) -> Unit): ImportResult {
            selections += jobId to encodingId
            return selectedResult
        }
        override suspend fun preview(stagingPath: String) = emptyList<org.bookreader.mobile.encoding.TxtEncodingPreview>()
        override suspend fun cancelEncoding(jobId: String) { if (cancelFails) error("DB unavailable") }
        override suspend fun markUnavailable(book: Book, availability: BookAvailability) {
            unavailable += book.id to availability
        }
        override suspend fun delete(bookId: String, stopReading: suspend () -> Unit): DeleteResult {
            if (deleteFails) error("DB unavailable")
            return deleteAction?.invoke(stopReading) ?: DeleteResult.Deleted
        }
    }

    private fun model(
        themes: ThemeStore = MemoryThemes(),
        onClose: () -> Unit = {},
        load: suspend () -> LibraryState,
    ): AppViewModel = AppViewModel(
        LibrarySessionFactory { LibrarySession(repository(load), onClose) }, themes, dispatcher,
    ).also(::own)

    private fun own(model: AppViewModel) {
        ownedModels.put("model_${System.identityHashCode(model)}", model)
    }

    private fun repository(load: suspend () -> LibraryState) = object : BookRepository {
        override suspend fun loadBooks(): LibraryState = load()
    }

    private class MemoryThemes(var value: ThemeMode = ThemeMode.SYSTEM) : ThemeStore {
        val writes = mutableListOf<ThemeMode>()
        var readFailure = false
        var writeFailure = false
        override fun read(): Result<ThemeMode> = if (readFailure) Result.failure(Exception()) else Result.success(value)
        override fun write(mode: ThemeMode): Result<Unit> {
            writes += mode
            if (writeFailure) return Result.failure(Exception())
            value = mode
            return Result.success(Unit)
        }
    }

    private class MemoryOnboardingStore(var completed: Boolean = false) : OnboardingStore {
        var readFailure = false
        var writeFailure = false
        override fun isCompleted(): Result<Boolean> = if (readFailure) Result.failure(Exception()) else Result.success(completed)
        override fun markCompleted(): Result<Unit> {
            if (writeFailure) return Result.failure(Exception())
            completed = true
            return Result.success(Unit)
        }
    }

    private class MemoryGlobalReaderSettings(
        var stored: org.bookreader.mobile.settings.ReaderSettings = org.bookreader.mobile.settings.ReaderSettings(),
    ) : GlobalReaderSettingsAccess {
        var readFailure = false
        var saveResult: org.bookreader.mobile.settings.ReaderSettingsWrite = org.bookreader.mobile.settings.ReaderSettingsWrite.SAVED
        override suspend fun loadGlobal(): org.bookreader.mobile.settings.GlobalReaderSettingsRead =
            if (readFailure) org.bookreader.mobile.settings.GlobalReaderSettingsRead.Error
            else org.bookreader.mobile.settings.GlobalReaderSettingsRead.Ready(
                org.bookreader.mobile.settings.LoadedGlobalReaderSettings(stored, null),
            )
        override suspend fun saveGlobal(
            expected: org.bookreader.mobile.settings.LoadedGlobalReaderSettings,
            global: org.bookreader.mobile.settings.ReaderSettings,
        ): org.bookreader.mobile.settings.ReaderSettingsWrite {
            if (saveResult != org.bookreader.mobile.settings.ReaderSettingsWrite.SAVED) return saveResult
            stored = global
            return org.bookreader.mobile.settings.ReaderSettingsWrite.SAVED
        }
    }
}
