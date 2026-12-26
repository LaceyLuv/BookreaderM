package org.bookreader.mobile.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveBookmarkLabelsTest {
    @Test fun epubLabelCombinesSanitizedTitlePositionAndProgressionFallback() {
        assertEquals(
            "2장 서막 · 14 / 120쪽",
            formatEpubBookmarkLabel("  2장\u0000\n\t서막  ", position = 14, totalPositions = 120, totalProgression = 0.12),
        )
        assertEquals(
            "2장 서막 · 14쪽",
            formatEpubBookmarkLabel("2장 서막", position = 14, totalPositions = null, totalProgression = 0.12),
        )
        assertEquals(
            "43%",
            formatEpubBookmarkLabel("   \u0000\n ", position = null, totalPositions = null, totalProgression = 0.426),
        )
        assertNull(formatEpubBookmarkLabel(null, position = 0, totalPositions = 10, totalProgression = Double.NaN))
    }

    @Test fun epubLabelTruncatesLongTitlesWithinBoundWithoutSplittingSurrogates() {
        val emoji = "😀"
        val longTitle = "가".repeat(190) + emoji + "끝"
        val formatted = formatEpubBookmarkLabel(longTitle, position = 7, totalPositions = 99)
        assertNotNull(formatted)
        val value = requireNotNull(formatted)
        assertTrue("Expected <= 200 chars, got ${value.length}", value.length <= MAX_ARCHIVE_BOOKMARK_LABEL_LENGTH)
        assertTrue(value.endsWith(" · 7 / 99쪽"))
        assertFalse(value.any { it.isISOControl() })
        for (i in value.indices) {
            if (value[i].isHighSurrogate()) {
                assertTrue(i + 1 < value.length && value[i + 1].isLowSurrogate())
            }
        }
    }

    @Test fun comicLabelUsesOneBasedPageFractionAndRejectsInvalidRanges() {
        assertEquals("1 / 24", formatComicBookmarkLabel(pageIndex = 0, totalPages = 24))
        assertEquals("24 / 24", formatComicBookmarkLabel(pageIndex = 23, totalPages = 24))
        assertNull(formatComicBookmarkLabel(pageIndex = -1, totalPages = 24))
        assertNull(formatComicBookmarkLabel(pageIndex = 24, totalPages = 24))
        assertNull(formatComicBookmarkLabel(pageIndex = 0, totalPages = 0))
    }
}
