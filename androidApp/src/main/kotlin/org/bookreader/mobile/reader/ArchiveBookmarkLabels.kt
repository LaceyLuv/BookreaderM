package org.bookreader.mobile.reader

import kotlin.math.roundToInt

internal const val MAX_ARCHIVE_BOOKMARK_LABEL_LENGTH = 200

/**
 * Formats a bounded, single-line automatic bookmark label for EPUB locators.
 * Control characters (including NUL) are stripped and truncation never splits a UTF-16 surrogate pair.
 */
internal fun formatEpubBookmarkLabel(
    title: String?,
    position: Int?,
    totalPositions: Int? = null,
    totalProgression: Double? = null,
): String? {
    val cleanTitle = sanitizeBookmarkSegment(title)
    val locationPart = when {
        position != null && position > 0 -> {
            if (totalPositions != null && totalPositions >= position) {
                "$position / ${totalPositions}쪽"
            } else {
                "${position}쪽"
            }
        }
        totalProgression != null && totalProgression.isFinite() && totalProgression in 0.0..1.0 -> {
            "${(totalProgression * 100.0).roundToInt().coerceIn(0, 100)}%"
        }
        else -> null
    }
    return when {
        cleanTitle != null && locationPart != null -> {
            val separator = " · "
            val maxTitleLen = (MAX_ARCHIVE_BOOKMARK_LABEL_LENGTH - separator.length - locationPart.length).coerceAtLeast(0)
            val boundedTitle = truncateSafely(cleanTitle, maxTitleLen).trimEnd()
            if (boundedTitle.isEmpty()) {
                truncateSafely(locationPart, MAX_ARCHIVE_BOOKMARK_LABEL_LENGTH).ifBlank { null }
            } else {
                "$boundedTitle$separator$locationPart"
            }
        }
        cleanTitle != null -> truncateSafely(cleanTitle, MAX_ARCHIVE_BOOKMARK_LABEL_LENGTH).trimEnd().ifBlank { null }
        locationPart != null -> truncateSafely(locationPart, MAX_ARCHIVE_BOOKMARK_LABEL_LENGTH).ifBlank { null }
        else -> null
    }
}

/** Formats a bounded automatic bookmark label for a comic archive page. */
internal fun formatComicBookmarkLabel(pageIndex: Int, totalPages: Int): String? {
    if (totalPages <= 0 || pageIndex !in 0 until totalPages) return null
    return "${pageIndex + 1} / $totalPages"
}

private fun sanitizeBookmarkSegment(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val builder = StringBuilder(raw.length.coerceAtMost(MAX_ARCHIVE_BOOKMARK_LABEL_LENGTH + 16))
    var lastWasSpace = true
    for (ch in raw) {
        when {
            ch.isISOControl() || ch.isWhitespace() -> {
                if (!lastWasSpace) {
                    builder.append(' ')
                    lastWasSpace = true
                }
            }
            else -> {
                builder.append(ch)
                lastWasSpace = false
            }
        }
    }
    val cleaned = builder.toString().trim()
    return cleaned.ifEmpty { null }
}

private fun truncateSafely(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    var end = maxChars
    if (end > 0 && text[end - 1].isHighSurrogate()) {
        end--
    }
    return text.substring(0, end)
}
