package org.bookreader.mobile.settings

import androidx.room.useWriterConnection
import androidx.room.execSQL
import java.nio.file.Files
import java.util.Comparator
import kotlinx.coroutines.runBlocking
import org.bookreader.mobile.database.*
import org.bookreader.mobile.locator.*
import kotlin.test.*

class ReaderSettingsRepositoryTest {
    @Test fun settingsRoundTripInheritAndRejectStaleEditorsWithoutChangingProgress() = fixture { db ->
        val repository = ReaderSettingsRepository(db)
        val first = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
        assertEquals(ReaderSettings(), first.effective)
        val book = db.bookDao().findBook("a")
        val progress = db.progressDao().findProgress("a", "revision")
        assertEquals(PageTransition.NONE, ReaderSettingsCodec.readGlobal(1, "{\"font\":\"SERIF\"}").pageTransition)
        assertNull(ReaderSettingsCodec.readGlobal(1, "{}").customFontId)
        assertEquals(ReaderFontWeight.NORMAL, ReaderSettingsCodec.readGlobal(1, "{}").fontWeight)
        val global = ReaderSettings(font = ReaderFont.NANUM_MYEONGJO, fontSizeSp = 24f, theme = ReaderTheme.SEPIA,
            pageTransition = PageTransition.SLIDE, customFontId = "a".repeat(64), fontWeight = ReaderFontWeight.BOLD)
        assertEquals(ReaderSettingsWrite.SAVED, repository.save(first, global, BookReaderPreferences(TxtReadingMode.PAGES)))
        val saved = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
        assertEquals(global.copy(readingMode = TxtReadingMode.PAGES), saved.effective)
        assertEquals(ReaderSettingsWrite.CONFLICT, repository.save(first, ReaderSettings(), BookReaderPreferences()))
        assertEquals(saved, assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value)
        assertEquals(ReaderSettingsWrite.SAVED, repository.save(saved, global, BookReaderPreferences()))
        assertEquals(global, assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value.effective)
        assertNull(db.readerSettingsDao().book("a"))
        assertEquals(book, db.bookDao().findBook("a"))
        assertEquals(progress, db.progressDao().findProgress("a", "revision"))
    }

    @Test fun malformedFutureAndOutOfRangeSettingsStayByteExactAndPreventStaleSave() = fixture { db ->
        val repository = ReaderSettingsRepository(db)
        val before = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
        val progress = db.progressDao().findProgress("a", "revision")
        for (raw in listOf(ReaderGlobalSettingsEntity(schemaVersion = 2, settingsJson = "{}"),
            ReaderGlobalSettingsEntity(schemaVersion = 1, settingsJson = "{bad"),
            ReaderGlobalSettingsEntity(schemaVersion = 1, settingsJson = "{\"fontSizeSp\":999}"),
            ReaderGlobalSettingsEntity(schemaVersion = 1, settingsJson = "{\"customFontId\":\"../../font.ttf\"}"),
            ReaderGlobalSettingsEntity(schemaVersion = 1, settingsJson = "{\"fontWeight\":\"INVALID\"}"),
            ReaderGlobalSettingsEntity(schemaVersion = 1, settingsJson = "{\"futureField\":true}"))) {
            db.readerSettingsDao().putGlobal(raw)
            assertEquals(ReaderSettingsRead.Error, repository.load("a"))
            assertEquals(ReaderSettingsWrite.CONFLICT, repository.save(before, ReaderSettings(), BookReaderPreferences()))
            assertEquals(raw, db.readerSettingsDao().global())
            assertEquals(progress, db.progressDao().findProgress("a", "revision"))
        }
    }

    @Test fun deletionCascadesOnlyBookOverridesAndLateSaveCannotRecreateBook() = fixture { db ->
        val repository = ReaderSettingsRepository(db)
        val before = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
        assertEquals(ReaderSettingsWrite.SAVED, repository.save(before, ReaderSettings(), BookReaderPreferences(TxtReadingMode.PAGES)))
        val saved = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
        db.useWriterConnection { it.execSQL("DELETE FROM books WHERE id = 'a'") }
        assertNull(db.readerSettingsDao().book("a"))
        assertNotNull(db.readerSettingsDao().global())
        assertEquals(ReaderSettingsWrite.CONFLICT, repository.save(saved, ReaderSettings(fontSizeSp = 30f), BookReaderPreferences()))
        assertNull(db.bookDao().findBook("a"))
        assertEquals(saved.rows.global, db.readerSettingsDao().global())
    }

    @Test fun comicOnlyOverridesRoundTripWithoutErasingInheritedReadingModeOrProgress() = fixture { db ->
        val repository = ReaderSettingsRepository(db)
        val before = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
        val progress = db.progressDao().findProgress("a", "revision")
        val override = BookReaderPreferences(comicDirection = ComicDirection.RTL, comicFit = ComicFit.WIDTH)
        assertEquals(ReaderSettingsWrite.SAVED, repository.save(before, ReaderSettings(), override))
        val read = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
        assertEquals(override, read.book)
        assertEquals(TxtReadingMode.SCROLL, read.effective.readingMode)
        assertEquals(ComicDirection.RTL, read.effective.comicDirection)
        assertEquals(ComicFit.WIDTH, read.effective.comicFit)
        assertNotNull(db.readerSettingsDao().book("a"))
        assertEquals(progress, db.progressDao().findProgress("a", "revision"))
        assertEquals(ReaderSettingsWrite.SAVED, repository.save(read, ReaderSettings(), BookReaderPreferences()))
        assertNull(db.readerSettingsDao().book("a"))
        assertEquals(ReaderSettings(), ReaderSettingsCodec.readGlobal(1, "{}"))
    }

    @Test fun granularFontWeightsRoundTripNormalizeCanonicalValuesAndRejectOutOfRange() = fixture { db ->
        val repository = ReaderSettingsRepository(db)
        var current = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
        val progress = db.progressDao().findProgress("a", "revision")

        // Legacy v1 JSON without fontWeightValue still decodes cleanly to effective weight.
        val legacyBold = ReaderSettingsCodec.readGlobal(1, "{\"fontWeight\":\"BOLD\"}")
        assertEquals(ReaderFontWeight.BOLD, legacyBold.fontWeight)
        assertNull(legacyBold.fontWeightValue)
        assertEquals(700, legacyBold.effectiveFontWeight)

        // Canonical weights (400 and 700) normalize fontWeightValue to null for exact compatibility.
        assertEquals(ReaderSettings(fontWeight = ReaderFontWeight.NORMAL, fontWeightValue = null), ReaderSettings().withFontWeight(400))
        assertEquals(ReaderSettings(fontWeight = ReaderFontWeight.BOLD, fontWeightValue = null), ReaderSettings().withFontWeight(700))

        // All 17 fine steps (100..900 by 50) round-trip cleanly through codec and Room DB.
        for (weight in ReaderSettings.MIN_FONT_WEIGHT..ReaderSettings.MAX_FONT_WEIGHT step ReaderSettings.FONT_WEIGHT_STEP) {
            val expected = ReaderSettings().withFontWeight(weight)
            assertEquals(weight, expected.effectiveFontWeight)
            assertEquals(ReaderSettingsWrite.SAVED, repository.save(current, expected, BookReaderPreferences()))
            current = assertIs<ReaderSettingsRead.Ready>(repository.load("a")).value
            assertEquals(expected, current.global)
            assertEquals(weight, current.effective.effectiveFontWeight)
        }

        // Out-of-range fontWeightValue fails closed without modifying stored bytes or progress.
        for (badJson in listOf("{\"fontWeightValue\":50}", "{\"fontWeightValue\":950}", "{\"fontWeightValue\":0}")) {
            val raw = ReaderGlobalSettingsEntity(schemaVersion = 1, settingsJson = badJson)
            db.readerSettingsDao().putGlobal(raw)
            assertEquals(ReaderSettingsRead.Error, repository.load("a"))
            assertEquals(raw, db.readerSettingsDao().global())
            assertEquals(progress, db.progressDao().findProgress("a", "revision"))
        }
    }

    @Test fun globalSettingsRoundTripOnEmptyLibrarySupportsSettingsGestureAndRejectsInvalidOrStaleWrites() = runBlocking {
        val folder = Files.createTempDirectory("reader-global-settings-")
        val db = createJvmDatabase(folder.resolve("reader.db"))
        try {
            val repository = ReaderSettingsRepository(db)
            val initial = assertIs<GlobalReaderSettingsRead.Ready>(repository.loadGlobal()).value
            assertNull(initial.row)
            assertEquals(TxtReadingMode.SCROLL, initial.global.readingMode)
            assertEquals(ReaderSettingsGesture.DOUBLE_TAP, initial.global.settingsGesture)
            assertEquals(ReaderSettingsGesture.DOUBLE_TAP, ReaderSettingsCodec.readGlobal(1, "{}").settingsGesture)

            val updated = initial.global.copy(
                readingMode = TxtReadingMode.PAGES,
                settingsGesture = ReaderSettingsGesture.LONG_PRESS,
                fontSizeSp = 22f,
            )
            assertEquals(ReaderSettingsWrite.SAVED, repository.saveGlobal(initial, updated))

            val reloaded = assertIs<GlobalReaderSettingsRead.Ready>(repository.loadGlobal()).value
            assertEquals(updated, reloaded.global)
            assertNotNull(reloaded.row)

            // Stale expected row must fail with CONFLICT without overwriting current global settings.
            assertEquals(ReaderSettingsWrite.CONFLICT, repository.saveGlobal(initial, ReaderSettings()))
            assertEquals(updated, assertIs<GlobalReaderSettingsRead.Ready>(repository.loadGlobal()).value.global)

            // Invalid settingsGesture fails closed and preserves raw bytes.
            val bad = ReaderGlobalSettingsEntity(schemaVersion = 1, settingsJson = "{\"settingsGesture\":\"INVALID\"}")
            db.readerSettingsDao().putGlobal(bad)
            assertEquals(GlobalReaderSettingsRead.Error, repository.loadGlobal())
            assertEquals(bad, db.readerSettingsDao().global())
            assertEquals(ReaderSettingsWrite.CONFLICT, repository.saveGlobal(reloaded, ReaderSettings()))
        } finally {
            db.close()
            Files.walk(folder).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun fixture(block: suspend (BookReaderDatabase) -> Unit) = runBlocking {
        val folder = Files.createTempDirectory("reader-settings-")
        val db = createJvmDatabase(folder.resolve("reader.db"))
        try {
            db.bookDao().insertBook(BookEntity("a", "TXT", "Own fixture", "a.txt", "books/a/original", "a".repeat(64),
                100, 1, 1, 1, currentRevision = "revision", encodingId = "utf-8", normalizationVersion = 1))
            db.progressDao().insertProgress(ReadingProgressEntity("a", "revision", "txt", 1,
                LocatorCodec().encode(TxtLocator("revision", TxtLocatorPayload(25))), 25.0, 1, 1, 1))
            block(db)
        } finally { db.close(); Files.walk(folder).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
}
