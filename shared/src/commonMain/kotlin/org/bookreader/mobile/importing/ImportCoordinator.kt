package org.bookreader.mobile.importing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bookreader.mobile.database.BookEntity
import org.bookreader.mobile.database.BookReaderDatabase
import org.bookreader.mobile.database.ImportJobEntity
import org.bookreader.mobile.model.isManagedRelativePath
import org.bookreader.mobile.model.BookFormat

// All import/recovery/deletion instances in this process share file ownership and serialization.
private val managedOperations = Mutex()

/** An additive restore may create a missing book, which an import can relink by fingerprint. */
internal suspend fun <T> withManagedBookOperations(action: suspend () -> T): T =
    managedOperations.withLock { action() }

class ImportCoordinator(
    private val database: BookReaderDatabase,
    private val files: ManagedImportFiles,
    private val newId: () -> String,
    private val now: () -> Long,
    private val faultHook: ImportFaultHook = ImportFaultHook { },
) {
    private val dao get() = database.importDao()

    suspend fun importTxt(request: ImportRequest, onProgress: suspend (ImportProgress) -> Unit = {}): ImportResult =
        importBook(request.copy(format = BookFormat.TXT), onProgress)

    suspend fun importBook(request: ImportRequest, onProgress: suspend (ImportProgress) -> Unit = {}): ImportResult = managedOperations.withLock {
        val limit = maxImportBytes(request.format)
        currentCoroutineContext().ensureActive()
        if (request.expectedBytes != null && request.expectedBytes > limit) return@withLock ImportResult.Failure(ImportErrorCode.TOO_LARGE)
        if (request.expectedBytes != null && request.expectedBytes < 0) return@withLock ImportResult.Failure(ImportErrorCode.SOURCE_UNAVAILABLE)
        val id = checkedId(newId())
        val bookId = checkedId(newId())
        val name = request.displayName.filter { it.code >= 32 && it.code != 127 }.take(256).ifBlank { "텍스트 파일.txt" }
        var job = ImportJobEntity(id, bookId, "imports/$id.part", "books/$bookId/original", "NEW", name, now(), now(), request.sourceUri, request.expectedBytes, encodingId = request.encodingId.takeIf { request.format == BookFormat.TXT }, format = request.format.name)
        try {
            dao.insertJob(job)
            faultHook.reached(ImportCheckpoint.JOURNALED)
            job = job.copy(state = "COPYING", updatedAt = now()).also { dao.updateJob(it) }
            faultHook.reached(ImportCheckpoint.COPYING)
            val fingerprint = files.copySource(request, job.stagingPath, limit) { bytes ->
                currentCoroutineContext().ensureActive()
                if (bytes !in 0..limit) throw ImportFailure(ImportErrorCode.TOO_LARGE)
                onProgress(ImportProgress(ImportPhase.COPYING, bytes, request.expectedBytes))
            }
            job = job.copy(state = "VALIDATING", bytesCopied = fingerprint.byteSize, sourceSha256 = fingerprint.sha256, updatedAt = now()).also { dao.updateJob(it) }
            faultHook.reached(ImportCheckpoint.COPIED)
            validateAndFinish(job, onProgress)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { fail(job.id, "CANCELLED", ImportErrorCode.INTERRUPTED) }
            throw cancelled
        } catch (failure: ImportFailure) {
            fail(job.id, "FAILED", failure.code)
            ImportResult.Failure(failure.code)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            // A failed commit is recoverable from FINALIZING; never delete its promoted file here.
            ImportResult.Failure(ImportErrorCode.DATABASE_UNAVAILABLE)
        }
    }

    suspend fun resumeValidation(jobId: String, encodingId: String, onProgress: suspend (ImportProgress) -> Unit = {}): ImportResult = managedOperations.withLock {
        val job = dao.findJob(jobId) ?: return@withLock ImportResult.Failure(ImportErrorCode.INVALID_JOURNAL)
        if (!owns(job) || job.state != "VALIDATING" || job.format != "TXT") return@withLock ImportResult.Failure(ImportErrorCode.INVALID_JOURNAL)
        if (encodingId !in setOf("utf-8", "utf-16le", "utf-16be", "cp949", "euc-kr")) return@withLock encodingRequired(job, ImportErrorCode.ENCODING_REQUIRED)
        val chosen = job.copy(encodingId = encodingId, failureCode = null, updatedAt = now()).also { dao.updateJob(it) }
        try { validateAndFinish(chosen, onProgress) }
        catch (cancelled: CancellationException) {
            withContext(NonCancellable) { fail(jobId, "CANCELLED", ImportErrorCode.INTERRUPTED) }
            throw cancelled
        }
        catch (failure: ImportFailure) { fail(jobId, "FAILED", failure.code); ImportResult.Failure(failure.code) }
        catch (_: Exception) { currentCoroutineContext().ensureActive(); ImportResult.Failure(ImportErrorCode.DATABASE_UNAVAILABLE) }
    }

    suspend fun cancelImport(jobId: String): Boolean = managedOperations.withLock {
        val job = dao.findJob(jobId) ?: return@withLock false
        if (!owns(job) || job.state !in setOf("NEW", "COPYING", "VALIDATING")) return@withLock false
        // A user cancellation must be durable before the UI advances to the next file.
        dao.updateJob(job.redacted().copy(state = "CANCELLED", failureCode = ImportErrorCode.INTERRUPTED.name, updatedAt = now()))
        try { cleanTerminalJob(job) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { currentCoroutineContext().ensureActive() } // Recovery retries cleanup.
        true
    }

    private suspend fun validateAndFinish(job: ImportJobEntity, onProgress: suspend (ImportProgress) -> Unit): ImportResult {
        onProgress(ImportProgress(ImportPhase.VALIDATING, job.bytesCopied, job.expectedBytes))
        val validation = try { validateJob(job, job.stagingPath) }
        catch (failure: ImportFailure) {
            if (job.format == "TXT" && (failure.code == ImportErrorCode.ENCODING_REQUIRED || failure.code == ImportErrorCode.INVALID_TEXT)) {
                val pending = job.copy(failureCode = failure.code.name, updatedAt = now()).also { dao.updateJob(it) }
                return encodingRequired(pending, failure.code)
            }
            throw failure
        }
        val validated = job.copy(encodingId = validation?.encodingId, normalizationVersion = validation?.normalizationVersion, failureCode = null, updatedAt = now())
        dao.updateJob(validated)
        faultHook.reached(ImportCheckpoint.VALIDATED)
        currentCoroutineContext().ensureActive()
        val finalizing = validated.copy(state = "FINALIZING", updatedAt = now()).also { dao.updateJob(it) }
        faultHook.reached(ImportCheckpoint.FINALIZING)
        // Cancellation after this boundary cannot leave a user-visible success without a commit.
        return withContext(NonCancellable) {
            onProgress(ImportProgress(ImportPhase.FINALIZING, job.bytesCopied, job.expectedBytes))
            finish(finalizing)
        }
    }

    private suspend fun validateJob(job: ImportJobEntity, path: String): TxtValidation? {
        val format = BookFormat.entries.firstOrNull { it.name == job.format } ?: throw ImportFailure(ImportErrorCode.INVALID_JOURNAL)
        val fingerprint = FileFingerprint(job.sourceSha256 ?: throw ImportFailure(ImportErrorCode.INVALID_JOURNAL), job.bytesCopied)
        if (fingerprint.byteSize > maxImportBytes(format)) throw ImportFailure(ImportErrorCode.TOO_LARGE)
        if (format == BookFormat.TXT) return files.validateTxt(path, fingerprint.sha256, job.encodingId)
        files.validateArchive(path, fingerprint, format)
        if (files.fingerprint(path, maxImportBytes(format)) != fingerprint) throw ImportFailure(ImportErrorCode.FILE_IO)
        return null
    }

    private suspend fun finish(job: ImportJobEntity): ImportResult.Success {
        check(owns(job))
        val format = BookFormat.valueOf(job.format)
        val limit = maxImportBytes(format)
        var duplicate = dao.findDuplicate(job.sourceSha256!!, job.bytesCopied)
        if (duplicate != null && duplicate.format != job.format) throw ImportFailure(ImportErrorCode.UNSUPPORTED_FORMAT)
        if (duplicate?.availability == "DELETING") throw ImportFailure(ImportErrorCode.BOOK_DELETING)
        if (duplicate?.availability == "READY") {
            val existing = duplicate
            val actual = files.fingerprint(existing.managedRelativePath, limit)
            if (actual == null) {
                // Only definite absence is relinkable. Permission/I/O/hash mismatch stays fail-closed.
                if (database.bookDao().markAvailability(existing.id, existing.currentRevision!!, "MISSING", now(), existing.activeSessionEpoch) != 1) throw ImportFailure(ImportErrorCode.EXISTING_COPY_UNAVAILABLE)
                duplicate = dao.findDuplicate(job.sourceSha256, job.bytesCopied)
            } else if (actual != FileFingerprint(job.sourceSha256, job.bytesCopied)) throw ImportFailure(ImportErrorCode.EXISTING_COPY_UNAVAILABLE)
        }
        if (duplicate?.availability != "READY") {
            if (duplicate != null && duplicate.availability != "MISSING") throw ImportFailure(ImportErrorCode.EXISTING_COPY_UNAVAILABLE)
            val finalFingerprint = files.fingerprint(job.finalRelativePath, limit)
            if (finalFingerprint != null && finalFingerprint != FileFingerprint(job.sourceSha256, job.bytesCopied)) throw ImportFailure(ImportErrorCode.INVALID_JOURNAL)
            if (finalFingerprint == null) files.promote(job.stagingPath, job.finalRelativePath)
            faultHook.reached(ImportCheckpoint.PROMOTED)
        }
        val candidate = BookEntity(
            id = job.proposedBookId, format = job.format, title = job.displayName.substringBeforeLast('.').ifBlank { job.displayName },
            originalDisplayName = job.displayName, managedRelativePath = job.finalRelativePath,
            sourceSha256 = job.sourceSha256, sourceByteSize = job.bytesCopied,
            currentRevision = if (format == BookFormat.TXT) txtContentRevision(job.sourceSha256, job.encodingId!!, job.normalizationVersion!!)
                else archiveContentRevision(format, job.sourceSha256),
            encodingId = job.encodingId, normalizationVersion = job.normalizationVersion, sourceUri = job.sourceUri,
            addedAt = job.createdAt, createdAt = job.createdAt, updatedAt = now(),
        )
        val committed = dao.commitImport(job.id, candidate, now())
        faultHook.reached(ImportCheckpoint.COMMITTED)
        try {
            cleanTerminalJob(job)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            // The transaction already committed. Cleanup remains retryable on the next recovery.
            try { dao.findJob(job.id)?.let { dao.updateJob(it.copy(failureCode = ImportErrorCode.FILE_IO.name)) } }
            catch (_: Exception) { currentCoroutineContext().ensureActive() }
        }
        return ImportResult.Success(committed.toBook(), committed.id != job.proposedBookId)
    }

    /** Returns pending encoding choices/recovered imports; interrupted source copies require reselection. */
    suspend fun recover(): List<ImportResult> = managedOperations.withLock {
        val outcomes = mutableListOf<ImportResult>()
        dao.redactLegacyJobs()
        for (book in dao.deletingBooks()) finishDelete(book)
        for (job in dao.listJobs()) {
            currentCoroutineContext().ensureActive()
            if (!owns(job)) { outcomes += ImportResult.Failure(ImportErrorCode.INVALID_JOURNAL); continue }
            try {
                val limit = maxImportBytes(BookFormat.valueOf(job.format))
                when (job.state) {
                    "FINALIZING" -> {
                        val path = if (files.fingerprint(job.finalRelativePath, limit) != null) job.finalRelativePath else job.stagingPath
                        val actual = files.fingerprint(path, limit)
                        if (job.sourceSha256 == null || actual != FileFingerprint(job.sourceSha256, job.bytesCopied)) throw ImportFailure(ImportErrorCode.INVALID_JOURNAL)
                        val validation = validateJob(job, path)
                        if (validation?.encodingId != job.encodingId || validation?.normalizationVersion != job.normalizationVersion) throw ImportFailure(ImportErrorCode.INVALID_JOURNAL)
                        outcomes += finish(job)
                    }
                    "VALIDATING" -> {
                        if (job.sourceSha256 != null && files.fingerprint(job.stagingPath, limit) == FileFingerprint(job.sourceSha256, job.bytesCopied)) {
                            outcomes += validateAndFinish(job, {})
                        } else { fail(job.id, "FAILED", ImportErrorCode.INTERRUPTED); outcomes += ImportResult.Failure(ImportErrorCode.INTERRUPTED) }
                    }
                    "NEW", "COPYING" -> { fail(job.id, "FAILED", ImportErrorCode.INTERRUPTED); outcomes += ImportResult.Failure(ImportErrorCode.INTERRUPTED) }
                    "COMMITTED", "FAILED", "CANCELLED" -> {
                        // COMMITTED is terminal, including after deletion: it never recreates a book.
                        cleanTerminalJob(job)
                    }
                    else -> outcomes += ImportResult.Failure(ImportErrorCode.INVALID_JOURNAL)
                }
            } catch (failure: ImportFailure) {
                fail(job.id, "FAILED", failure.code)
                outcomes += ImportResult.Failure(failure.code)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { currentCoroutineContext().ensureActive(); outcomes += ImportResult.Failure(ImportErrorCode.DATABASE_UNAVAILABLE) }
        }
        outcomes
    }

    suspend fun deleteBook(bookId: String, stopReading: suspend () -> Unit = {}): DeleteResult = managedOperations.withLock {
        try {
            val book = dao.beginDelete(bookId, now()) ?: return@withLock DeleteResult.Missing
            faultHook.reached(ImportCheckpoint.DELETING)
            stopReading()
            finishDelete(book)
            DeleteResult.Deleted
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: ImportFailure) { DeleteResult.Failure(failure.code) }
        catch (_: Exception) { currentCoroutineContext().ensureActive(); DeleteResult.Failure(ImportErrorCode.DATABASE_UNAVAILABLE) }
    }

    /** Validate the durable original before changing interpretation; old revision records are never removed. */
    suspend fun changeTxtEncoding(bookId: String, expectedRevision: String, encoding: String,
        stopReading: suspend () -> Unit = {}, onCommitting: suspend () -> Unit = {}): EncodingChangeResult = managedOperations.withLock {
        val request = currentCoroutineContext()
        try {
            if (encoding !in setOf("utf-8", "utf-16le", "utf-16be", "cp949", "euc-kr"))
                return@withLock EncodingChangeResult.Failure(ImportErrorCode.ENCODING_REQUIRED)
            val book = dao.findBook(bookId) ?: return@withLock EncodingChangeResult.Failure(ImportErrorCode.SOURCE_UNAVAILABLE)
            if (book.availability != "READY" || book.format != "TXT" || book.currentRevision != expectedRevision)
                return@withLock EncodingChangeResult.Failure(ImportErrorCode.EXISTING_COPY_UNAVAILABLE)
            if (!isBookPath(book.managedRelativePath) || dao.references(book.managedRelativePath) != 1)
                return@withLock EncodingChangeResult.Failure(ImportErrorCode.INVALID_JOURNAL)
            val before = files.fingerprint(book.managedRelativePath, MAX_TXT_BYTES)
            if (before != FileFingerprint(book.sourceSha256, book.sourceByteSize))
                return@withLock EncodingChangeResult.Failure(ImportErrorCode.EXISTING_COPY_UNAVAILABLE)
            val validation = files.validateTxt(book.managedRelativePath, book.sourceSha256, encoding)
            if (files.fingerprint(book.managedRelativePath, MAX_TXT_BYTES) != before)
                return@withLock EncodingChangeResult.Failure(ImportErrorCode.EXISTING_COPY_UNAVAILABLE)
            val revision = txtContentRevision(book.sourceSha256, validation.encodingId, validation.normalizationVersion)
            // A bad record in the destination interpretation remains an error, never a fresh start.
            val progress = org.bookreader.mobile.repository.RoomProgressRepository(database).loadProgress(bookId, revision)
            if (progress is org.bookreader.mobile.repository.ProgressReadResult.Error)
                return@withLock EncodingChangeResult.Failure(ImportErrorCode.DATABASE_UNAVAILABLE)
            stopReading()
            onCommitting()
            request.ensureActive()
            val changed = dao.switchTxtInterpretation(book, validation.encodingId, revision,
                validation.normalizationVersion, now()) { request.ensureActive() }
                ?: return@withLock EncodingChangeResult.Failure(ImportErrorCode.EXISTING_COPY_UNAVAILABLE)
            EncodingChangeResult.Changed(changed.toBook(), progress is org.bookreader.mobile.repository.ProgressReadResult.Found)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: ImportFailure) { EncodingChangeResult.Failure(failure.code) }
        catch (_: Exception) { request.ensureActive(); EncodingChangeResult.Failure(ImportErrorCode.DATABASE_UNAVAILABLE) }
    }

    private suspend fun finishDelete(book: BookEntity) {
        if (!isBookPath(book.managedRelativePath)) throw ImportFailure(ImportErrorCode.INVALID_JOURNAL)
        // A corrupt shared path must never cause another book's file to be removed.
        if (dao.references(book.managedRelativePath) != 1) throw ImportFailure(ImportErrorCode.INVALID_JOURNAL)
        files.remove(book.managedRelativePath)
        faultHook.reached(ImportCheckpoint.FILE_REMOVED)
        dao.finishDelete(book.id)
    }

    private suspend fun fail(id: String, state: String, code: ImportErrorCode) {
        try {
            val job = dao.findJob(id) ?: return
            if (!owns(job) || job.state in setOf("COMMITTED", "FAILED", "CANCELLED")) return
            dao.updateJob(job.redacted().copy(state = state, failureCode = code.name, updatedAt = now()))
            cleanTerminalJob(job)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            // Preserve the original failure/cancellation. Journal recovery retries failed cleanup.
        }
    }

    // Keep a retryable journal until both paths are accounted for, including after a crash.
    private suspend fun cleanTerminalJob(job: ImportJobEntity) {
        try { removeUnreferenced(job.stagingPath) }
        finally { removeUnreferenced(job.finalRelativePath) }
        dao.forgetCleanedJob(job.id)
    }

    private suspend fun removeUnreferenced(path: String) { if (dao.references(path) == 0) files.remove(path) }
    private fun encodingRequired(job: ImportJobEntity, code: ImportErrorCode) = ImportResult.EncodingRequired(job.id, job.stagingPath, job.displayName, code)
    private fun owns(job: ImportJobEntity): Boolean = BookFormat.entries.any { it.name == job.format } && validId(job.id) && validId(job.proposedBookId) &&
        job.stagingPath == "imports/${job.id}.part" && job.finalRelativePath == "books/${job.proposedBookId}/original"
    private fun checkedId(value: String): String { require(validId(value)); return value }
    private fun validId(value: String): Boolean = value.length in 1..64 && value.all { it.isLetterOrDigit() && it.code < 128 || it == '-' }
    private fun isBookPath(path: String): Boolean = isManagedRelativePath(path) && path.split('/').let { it.size == 3 && it[0] == "books" && validId(it[1]) && it[2] == "original" }
}
