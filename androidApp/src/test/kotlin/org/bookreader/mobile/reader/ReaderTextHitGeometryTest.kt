package org.bookreader.mobile.reader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTextHitGeometryTest {
    @Test fun paddedRectMatchesGlyphInteriorAndBorderButRejectsBlankAndEmptyLines() {
        // Interior and within padding hit.
        assertTrue(isPointInPaddedRect(50f, 20f, left = 10f, top = 10f, right = 100f, bottom = 30f, paddingPx = 4f))
        assertTrue(isPointInPaddedRect(104f, 34f, left = 10f, top = 10f, right = 100f, bottom = 30f, paddingPx = 4f))

        // Trailing space to the right of a short line misses.
        assertFalse(isPointInPaddedRect(120f, 20f, left = 10f, top = 10f, right = 100f, bottom = 30f, paddingPx = 4f))

        // Space below the last line misses.
        assertFalse(isPointInPaddedRect(50f, 40f, left = 10f, top = 10f, right = 100f, bottom = 30f, paddingPx = 4f))

        // Empty/blank line (zero width or zero height) always misses even with padding.
        assertFalse(isPointInPaddedRect(10f, 20f, left = 10f, top = 10f, right = 10f, bottom = 30f, paddingPx = 4f))
        assertFalse(isPointInPaddedRect(50f, 10f, left = 10f, top = 10f, right = 100f, bottom = 10f, paddingPx = 4f))
    }
}
