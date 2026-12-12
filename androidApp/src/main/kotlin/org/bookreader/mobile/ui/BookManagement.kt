package org.bookreader.mobile.ui

import org.bookreader.mobile.importing.DeleteResult
import org.bookreader.mobile.importing.ImportProgress
import org.bookreader.mobile.importing.ImportResult
import org.bookreader.mobile.importing.IncomingDocument

interface BookManagement {
    suspend fun recover(): List<ImportResult>
    suspend fun import(document: IncomingDocument, onProgress: suspend (ImportProgress) -> Unit): ImportResult
    suspend fun selectEncoding(jobId: String, encodingId: String, onProgress: suspend (ImportProgress) -> Unit): ImportResult
    suspend fun preview(stagingPath: String): List<org.bookreader.mobile.encoding.TxtEncodingPreview>
    suspend fun cancelEncoding(jobId: String)
    suspend fun setBatchActive(active: Boolean) = Unit
    suspend fun consumeInterruptedBatch(): Boolean = false
    suspend fun markUnavailable(book: org.bookreader.mobile.model.Book, availability: org.bookreader.mobile.model.BookAvailability)
    suspend fun delete(bookId: String, stopReading: suspend () -> Unit = {}): DeleteResult
    suspend fun changeEncoding(book: org.bookreader.mobile.model.Book, encoding: String,
        stopReading: suspend () -> Unit, onCommitting: suspend () -> Unit): org.bookreader.mobile.importing.EncodingChangeResult =
        org.bookreader.mobile.importing.EncodingChangeResult.Failure(org.bookreader.mobile.importing.ImportErrorCode.UNSUPPORTED_FORMAT)
}

data class BookEncodingUi(val book: org.bookreader.mobile.model.Book,
    val previews: List<org.bookreader.mobile.encoding.TxtEncodingPreview> = emptyList(),
    val loading: Boolean = true, val working: Boolean = false, val committing: Boolean = false,
    val error: String? = null)

data class BatchImportUi(val total: Int, val completed: Int = 0, val added: Int = 0, val duplicates: Int = 0,
    val failures: Int = 0, val active: Boolean = true, val cancelled: Boolean = false, val results: List<String> = emptyList())

sealed interface ImportUiState {
    data object Idle : ImportUiState
    data class ConfirmShare(val document: IncomingDocument) : ImportUiState
    data class Working(val progress: ImportProgress? = null) : ImportUiState
    data class SelectEncoding(val jobId: String, val origin: org.bookreader.mobile.importing.DocumentOrigin, val previews: List<org.bookreader.mobile.encoding.TxtEncodingPreview> = emptyList(),
        val displayName: String = "") : ImportUiState
    data class Complete(val result: ImportResult.Success) : ImportUiState
    data class Error(
        val message: String,
        val code: org.bookreader.mobile.importing.ImportErrorCode? = null,
        val phase: org.bookreader.mobile.importing.ImportPhase? = null,
    ) : ImportUiState
}
