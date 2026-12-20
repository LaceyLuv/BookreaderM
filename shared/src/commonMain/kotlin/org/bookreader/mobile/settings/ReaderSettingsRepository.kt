package org.bookreader.mobile.settings

import kotlinx.coroutines.CancellationException
import androidx.room.useReaderConnection
import androidx.room.deferredTransaction
import org.bookreader.mobile.database.BookReaderDatabase
import org.bookreader.mobile.database.BookReaderPreferencesEntity
import org.bookreader.mobile.database.ReaderGlobalSettingsEntity
import org.bookreader.mobile.database.ReaderSettingsRows

data class LoadedReaderSettings(
    val bookId: String,
    val global: ReaderSettings,
    val book: BookReaderPreferences,
    val rows: ReaderSettingsRows,
) {
    val effective: ReaderSettings get() = global.copy(readingMode = book.readingMode ?: global.readingMode,
        comicDirection = book.comicDirection ?: global.comicDirection, comicFit = book.comicFit ?: global.comicFit)
}

data class LoadedGlobalReaderSettings(
    val global: ReaderSettings,
    val row: ReaderGlobalSettingsEntity?,
)

sealed interface GlobalReaderSettingsRead {
    data class Ready(val value: LoadedGlobalReaderSettings) : GlobalReaderSettingsRead
    data object Error : GlobalReaderSettingsRead
}

sealed interface ReaderSettingsRead {
    data class Ready(val value: LoadedReaderSettings) : ReaderSettingsRead
    data object Error : ReaderSettingsRead
}
enum class ReaderSettingsWrite { SAVED, CONFLICT, ERROR }

class ReaderSettingsRepository(private val database: BookReaderDatabase) {
    suspend fun loadGlobal(): GlobalReaderSettingsRead = try {
        val row = database.useReaderConnection { connection ->
            connection.deferredTransaction { database.readerSettingsDao().global() }
        }
        GlobalReaderSettingsRead.Ready(LoadedGlobalReaderSettings(
            row?.let { ReaderSettingsCodec.readGlobal(it.schemaVersion, it.settingsJson) } ?: ReaderSettings(),
            row,
        ))
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { GlobalReaderSettingsRead.Error }

    suspend fun saveGlobal(expected: LoadedGlobalReaderSettings, global: ReaderSettings): ReaderSettingsWrite = try {
        val updated = database.readerSettingsDao().saveGlobal(
            expected.row,
            ReaderGlobalSettingsEntity(schemaVersion = ReaderSettingsCodec.VERSION, settingsJson = ReaderSettingsCodec.write(global)),
        )
        if (updated) ReaderSettingsWrite.SAVED else ReaderSettingsWrite.CONFLICT
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { ReaderSettingsWrite.ERROR }

    suspend fun load(bookId: String): ReaderSettingsRead = try {
        val rows = database.useReaderConnection { connection ->
            connection.deferredTransaction { database.readerSettingsDao().read(bookId) }
        }
        ReaderSettingsRead.Ready(LoadedReaderSettings(bookId,
            rows.global?.let { ReaderSettingsCodec.readGlobal(it.schemaVersion, it.settingsJson) } ?: ReaderSettings(),
            rows.book?.let { ReaderSettingsCodec.readBook(it.schemaVersion, it.preferencesJson) } ?: BookReaderPreferences(), rows))
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { ReaderSettingsRead.Error }

    suspend fun save(expected: LoadedReaderSettings, global: ReaderSettings, book: BookReaderPreferences): ReaderSettingsWrite = try {
        val updated = database.readerSettingsDao().save(expected.bookId, expected.rows,
            ReaderGlobalSettingsEntity(schemaVersion = ReaderSettingsCodec.VERSION, settingsJson = ReaderSettingsCodec.write(global)),
            if (book == BookReaderPreferences()) null else BookReaderPreferencesEntity(expected.bookId,
                ReaderSettingsCodec.VERSION, ReaderSettingsCodec.write(book)))
        if (updated) ReaderSettingsWrite.SAVED else ReaderSettingsWrite.CONFLICT
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { ReaderSettingsWrite.ERROR }
}
