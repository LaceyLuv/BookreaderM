package org.bookreader.mobile.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextLayoutResult

/** Pure geometry check so blank lines, trailing line space, and margins stay reachable for LONG_PRESS. */
internal fun isPointInPaddedRect(
    x: Float,
    y: Float,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    paddingPx: Float,
): Boolean {
    if (right <= left || bottom <= top) return false
    return x >= left - paddingPx &&
        x <= right + paddingPx &&
        y >= top - paddingPx &&
        y <= bottom + paddingPx
}

/**
 * Returns true only when [position] falls on a visible, non-whitespace glyph in [this] layout.
 * Blank lines, trailing space right of short lines, and space below the last line return false
 * so LONG_PRESS can open ReaderSettingsDialog without interfering with text selection on words.
 */
internal fun TextLayoutResult.hitsVisibleText(position: Offset, paddingPx: Float = 4f): Boolean {
    if (lineCount <= 0) return false
    if (position.x < -paddingPx || position.y < -paddingPx) return false
    if (position.x > size.width + paddingPx || position.y > size.height + paddingPx) return false

    val line = getLineForVerticalPosition(position.y.coerceIn(0f, size.height.toFloat()))
    if (line !in 0 until lineCount) return false

    val lineTop = getLineTop(line)
    val lineBottom = getLineBottom(line)
    val lineLeft = getLineLeft(line)
    val lineRight = getLineRight(line)
    if (!isPointInPaddedRect(position.x, position.y, lineLeft, lineTop, lineRight, lineBottom, paddingPx)) {
        return false
    }

    val text = layoutInput.text
    val lineStart = getLineStart(line)
    val lineEnd = getLineEnd(line, visibleEnd = true).coerceAtMost(text.length)
    if (lineEnd <= lineStart) return false

    val clamped = Offset(
        position.x.coerceIn(lineLeft, lineRight),
        position.y.coerceIn(lineTop, lineBottom),
    )
    val nearest = getOffsetForPosition(clamped)
    for (candidate in intArrayOf(nearest - 1, nearest)) {
        if (candidate !in lineStart until lineEnd) continue
        if (text[candidate].isWhitespace()) continue
        val box: Rect = getBoundingBox(candidate)
        if (isPointInPaddedRect(position.x, position.y, box.left, box.top, box.right, box.bottom, paddingPx)) {
            return true
        }
    }
    return false
}
