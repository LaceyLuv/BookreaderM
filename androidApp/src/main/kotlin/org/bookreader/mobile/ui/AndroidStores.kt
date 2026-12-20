package org.bookreader.mobile.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import org.bookreader.mobile.database.AndroidDatabaseOwner
import org.bookreader.mobile.repository.DatabaseFailureDiagnostic
import org.bookreader.mobile.repository.DatabaseFailureStage
import org.bookreader.mobile.repository.failureTypes
import org.bookreader.mobile.repository.RoomBookRepository

const val INITIAL_SETUP_COMPLETED_KEY = "initial_setup_completed"

class AndroidThemeStore(private val preferences: SharedPreferences) : ThemeStore {
    override fun read(): Result<ThemeMode> = runCatching {
        val stored = preferences.getString("app_theme", null) ?: return@runCatching ThemeMode.SYSTEM
        ThemeMode.entries.firstOrNull { it.name == stored }
            ?: error("Unsupported stored theme")
    }

    // KTX edit returns Unit; the commit Boolean is required to report failed durable writes.
    @SuppressLint("UseKtx")
    override fun write(mode: ThemeMode): Result<Unit> = runCatching {
        check(preferences.edit().putString("app_theme", mode.name).commit())
    }
}

class AndroidOnboardingStore(private val preferences: SharedPreferences) : OnboardingStore {
    override fun isCompleted(): Result<Boolean> = runCatching {
        preferences.getBoolean(INITIAL_SETUP_COMPLETED_KEY, false)
    }

    // KTX edit returns Unit; the commit Boolean is required to report failed durable writes.
    @SuppressLint("UseKtx")
    override fun markCompleted(): Result<Unit> = runCatching {
        check(preferences.edit().putBoolean(INITIAL_SETUP_COMPLETED_KEY, true).commit())
    }
}

fun androidGlobalReaderSettingsAccess(context: Context): GlobalReaderSettingsAccess {
    val app = context.applicationContext
    return object : GlobalReaderSettingsAccess {
        private fun repository() = org.bookreader.mobile.settings.ReaderSettingsRepository(AndroidDatabaseOwner.borrow(app))
        override suspend fun loadGlobal() = repository().loadGlobal()
        override suspend fun saveGlobal(
            expected: org.bookreader.mobile.settings.LoadedGlobalReaderSettings,
            global: org.bookreader.mobile.settings.ReaderSettings,
        ) = repository().saveGlobal(expected, global)
    }
}

fun androidLibrarySessionFactory(context: Context): LibrarySessionFactory {
    val appContext = context.applicationContext
    return LibrarySessionFactory {
        val database = AndroidDatabaseOwner.borrow(appContext)
        LibrarySession(RoomBookRepository(database), close = {}).apply {
            progressRepository = org.bookreader.mobile.repository.RoomProgressRepository(database)
            libraryManager = org.bookreader.mobile.library.RoomLibraryManager(database, System::currentTimeMillis)
        }
    }
}


fun androidReaderFactory(context: Context): (org.bookreader.mobile.model.Book, kotlinx.coroutines.CoroutineScope) -> org.bookreader.mobile.reader.TxtReaderController {
    val app = context.applicationContext
    val activationGate = org.bookreader.mobile.reader.ReaderActivationGate()
    return { book, scope ->
        val progressAccess = AndroidReaderProgressAccess(app, book, scope, activationGate)
        org.bookreader.mobile.reader.TxtReaderController(book,
            java.io.File(java.io.File(app.filesDir, "managed"), book.managedRelativePath),
            java.io.File(app.cacheDir, "txt"), progressAccess, scope,
            object : org.bookreader.mobile.reader.ReaderSettingsAccess {
                private fun repository() = org.bookreader.mobile.settings.ReaderSettingsRepository(AndroidDatabaseOwner.borrow(app))
                override suspend fun load(bookId: String) = repository().load(bookId)
                override suspend fun save(expected: org.bookreader.mobile.settings.LoadedReaderSettings,
                    global: org.bookreader.mobile.settings.ReaderSettings,
                    book: org.bookreader.mobile.settings.BookReaderPreferences) = repository().save(expected, global, book)
            }, object : org.bookreader.mobile.reader.ReaderBookmarkAccess {
                private fun repository() = org.bookreader.mobile.repository.RoomBookmarkRepository(AndroidDatabaseOwner.borrow(app))
                override suspend fun load(bookId: String, revision: String, cursor: org.bookreader.mobile.repository.BookmarkCursor?) = repository().load(bookId, revision, cursor)
                override suspend fun add(id: String, session: org.bookreader.mobile.repository.ProgressSession,
                    locator: org.bookreader.mobile.locator.TxtLocator, label: String?, now: Long) = repository().add(id, session, locator, label, now)
                override suspend fun delete(bookId: String, id: String) = repository().delete(bookId, id)
            }, org.bookreader.mobile.toc.RoomTxtTocRepository(AndroidDatabaseOwner.borrow(app)),
            org.bookreader.mobile.annotation.RoomTxtAnnotationsRepository(AndroidDatabaseOwner.borrow(app)))
    }
}

private class AndroidReaderProgressAccess(
    private val context: Context,
    private val book: org.bookreader.mobile.model.Book,
    private val owner: kotlinx.coroutines.CoroutineScope,
    private val activationGate: org.bookreader.mobile.reader.ReaderActivationGate,
) : org.bookreader.mobile.reader.ReaderProgressAccess {
    private val mutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var lastFailure: DatabaseFailureDiagnostic? = null
    private val onDatabaseFailure: (DatabaseFailureStage, Exception) -> Unit = { stage, failure ->
        lastFailure = DatabaseFailureDiagnostic(stage, failureTypes(failure))
    }
    override fun lastDatabaseFailure() = lastFailure
    private suspend fun <T> database(stage: DatabaseFailureStage,
        action: suspend (org.bookreader.mobile.database.BookReaderDatabase) -> T): T =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            mutex.lock()
            try {
                lastFailure = null
                var failureStage = DatabaseFailureStage.OPEN_DATABASE
                try {
                    val db = AndroidDatabaseOwner.borrow(context)
                    failureStage = stage
                    action(db)
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    onDatabaseFailure(failureStage, failure)
                    throw failure
                }
            } finally { mutex.unlock() }
        }
    override suspend fun load(bookId: String, revision: String) = database(DatabaseFailureStage.READ_PROGRESS) {
        org.bookreader.mobile.repository.RoomProgressRepository(it, onDatabaseFailure = onDatabaseFailure).loadProgress(bookId, revision)
    }
    override suspend fun startReadySession(bookId: String, revision: String, restoredLocator: org.bookreader.mobile.locator.ContentLocator?): org.bookreader.mobile.repository.ReadySessionResult =
        activationGate.run(owner) { checkActive ->
            require(book.id == bookId && book.currentRevision == revision)
            lastFailure = null
            var stage = DatabaseFailureStage.OPEN_DATABASE
            try {
                val db = AndroidDatabaseOwner.borrow(context)
                stage = DatabaseFailureStage.VERIFY_AVAILABILITY
                db.useWriterConnection { connection ->
                    checkActive()
                    connection.immediateTransaction {
                        // Both availability and activation roll back if the Reader was closed
                        // while Room was waiting or executing under its database-owned Job.
                        checkActive()
                        db.bookDao().restoreVerifiedAvailability(bookId, revision, book.sourceSha256,
                            book.sourceByteSize, System.currentTimeMillis())
                        val result = org.bookreader.mobile.repository.RoomProgressWriter(db,
                            onDatabaseFailure, System::currentTimeMillis)
                            .startReadySession(bookId, revision, restoredLocator)
                        checkActive()
                        result
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { onDatabaseFailure(stage, failure); throw failure }
        }
    override suspend fun save(event: org.bookreader.mobile.repository.ProgressWriteEvent) = database(DatabaseFailureStage.SAVE_COMMIT) {
        org.bookreader.mobile.repository.RoomProgressWriter(it, onDatabaseFailure, System::currentTimeMillis).save(event)
    }
    override suspend fun flush() { mutex.lock(); mutex.unlock() }
}

private val cachedEpubAnnotationScript = java.util.concurrent.atomic.AtomicReference<String?>(null)

private suspend fun verifyManagedArchive(
    files: org.bookreader.mobile.importing.AndroidManagedImportFiles,
    book: org.bookreader.mobile.model.Book,
    file: java.io.File,
    maxBytes: Long,
) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    if (!file.exists()) {
        throw org.bookreader.mobile.reader.ArchiveSourceException(
            org.bookreader.mobile.model.BookAvailability.MISSING,
            "Managed archive file is missing",
        )
    }
    if (book.currentRevision != org.bookreader.mobile.importing.archiveContentRevision(book.format, book.sourceSha256)) {
        throw org.bookreader.mobile.reader.ArchiveSourceException(
            org.bookreader.mobile.model.BookAvailability.CORRUPT,
            "Managed archive revision mismatch",
        )
    }
    val actual = try {
        files.fingerprint(book.managedRelativePath, maxBytes)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: org.bookreader.mobile.importing.ImportFailure) {
        if (failure.code == org.bookreader.mobile.importing.ImportErrorCode.TOO_LARGE) {
            throw org.bookreader.mobile.reader.ArchiveSourceException(
                org.bookreader.mobile.model.BookAvailability.CORRUPT,
                "Managed archive exceeded size limit",
            )
        }
        throw failure
    }
    if (actual == null) {
        throw org.bookreader.mobile.reader.ArchiveSourceException(
            org.bookreader.mobile.model.BookAvailability.MISSING,
            "Managed archive file disappeared",
        )
    }
    if (actual != org.bookreader.mobile.importing.FileFingerprint(book.sourceSha256, book.sourceByteSize)) {
        throw org.bookreader.mobile.reader.ArchiveSourceException(
            org.bookreader.mobile.model.BookAvailability.CORRUPT,
            "Managed archive fingerprint mismatch",
        )
    }
}

fun androidEpubReaderFactory(context: Context): (org.bookreader.mobile.model.Book, kotlinx.coroutines.CoroutineScope) -> org.bookreader.mobile.epub.EpubReaderController {
    val app = context.applicationContext
    val gate = org.bookreader.mobile.reader.ReaderActivationGate()
    return { book, scope ->
        val files = org.bookreader.mobile.importing.AndroidManagedImportFiles(app)
        val managedFile = java.io.File(java.io.File(app.filesDir, "managed"), book.managedRelativePath)
        org.bookreader.mobile.epub.EpubReaderController(book,
            managedFile, verifySource = {
                verifyManagedArchive(files, book, managedFile, org.bookreader.mobile.importing.MAX_EPUB_BYTES)
            }, AndroidReaderProgressAccess(app, book, scope, gate), scope,
            object : org.bookreader.mobile.reader.ReaderSettingsAccess {
                private fun repository() = org.bookreader.mobile.settings.ReaderSettingsRepository(AndroidDatabaseOwner.borrow(app))
                override suspend fun load(bookId: String) = repository().load(bookId)
                override suspend fun save(expected: org.bookreader.mobile.settings.LoadedReaderSettings,
                    global: org.bookreader.mobile.settings.ReaderSettings, book: org.bookreader.mobile.settings.BookReaderPreferences) = repository().save(expected, global, book)
            }, object : org.bookreader.mobile.epub.ArchiveBookmarkAccess {
                private fun repository() = org.bookreader.mobile.repository.RoomBookmarkRepository(AndroidDatabaseOwner.borrow(app))
                override suspend fun load(bookId: String, revision: String, cursor: org.bookreader.mobile.repository.BookmarkCursor?) = repository().load(bookId, revision, cursor)
                override suspend fun add(id: String, session: org.bookreader.mobile.repository.ProgressSession,
                    locator: org.bookreader.mobile.locator.ContentLocator, label: String?, now: Long) = repository().add(id, session, locator, label, now)
                override suspend fun delete(bookId: String, id: String) = repository().delete(bookId, id)
            }, org.bookreader.mobile.reader.UserFontStore(app),
            org.bookreader.mobile.annotation.RoomEpubAnnotationsRepository(AndroidDatabaseOwner.borrow(app)),
            annotationScript = "",
            cacheDirectory = java.io.File(app.cacheDir, "epub"),
            loadAnnotationScript = {
                cachedEpubAnnotationScript.get() ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    app.assets.open("reader/epub-annotation-anchor.js").bufferedReader().use { it.readText() }
                }.also { cachedEpubAnnotationScript.compareAndSet(null, it) }
            })
    }
}

fun androidComicReaderFactory(context: Context): (org.bookreader.mobile.model.Book, kotlinx.coroutines.CoroutineScope) -> org.bookreader.mobile.comic.ComicReaderController {
    val app = context.applicationContext
    val gate = org.bookreader.mobile.reader.ReaderActivationGate()
    return { book, scope ->
        val files = org.bookreader.mobile.importing.AndroidManagedImportFiles(app)
        val managedFile = java.io.File(java.io.File(app.filesDir, "managed"), book.managedRelativePath)
        org.bookreader.mobile.comic.ComicReaderController(book,
            managedFile, java.io.File(app.cacheDir, "comic"), verifySource = {
                verifyManagedArchive(files, book, managedFile, org.bookreader.mobile.importing.MAX_COMIC_BYTES)
            }, AndroidReaderProgressAccess(app, book, scope, gate), scope,
            object : org.bookreader.mobile.reader.ReaderSettingsAccess {
                private fun repository() = org.bookreader.mobile.settings.ReaderSettingsRepository(AndroidDatabaseOwner.borrow(app))
                override suspend fun load(bookId: String) = repository().load(bookId)
                override suspend fun save(expected: org.bookreader.mobile.settings.LoadedReaderSettings,
                    global: org.bookreader.mobile.settings.ReaderSettings, book: org.bookreader.mobile.settings.BookReaderPreferences) = repository().save(expected, global, book)
            }, object : org.bookreader.mobile.epub.ArchiveBookmarkAccess {
                private fun repository() = org.bookreader.mobile.repository.RoomBookmarkRepository(AndroidDatabaseOwner.borrow(app))
                override suspend fun load(bookId: String, revision: String, cursor: org.bookreader.mobile.repository.BookmarkCursor?) = repository().load(bookId, revision, cursor)
                override suspend fun add(id: String, session: org.bookreader.mobile.repository.ProgressSession,
                    locator: org.bookreader.mobile.locator.ContentLocator, label: String?, now: Long) = repository().add(id, session, locator, label, now)
                override suspend fun delete(bookId: String, id: String) = repository().delete(bookId, id)
            })
    }
}
