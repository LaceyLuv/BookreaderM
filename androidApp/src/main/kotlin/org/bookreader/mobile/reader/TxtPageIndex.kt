package org.bookreader.mobile.reader

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only UTF-16 boundaries are retained (at most 2 MiB), never whole-book text/layouts. */
class TxtPageIndex private constructor(private val starts: LongArray) {
    val total: Int get() = starts.size
    internal fun pageStarts(): LongArray = starts.copyOf()
    fun pageAt(offset: Long): Int {
        val found = starts.binarySearch(offset)
        return (if (found >= 0) found else -found - 2).coerceIn(0, starts.lastIndex) + 1
    }
    companion object {
        internal const val MAX_PAGES = 250_000
        internal fun fromValidatedStarts(starts: LongArray): TxtPageIndex = TxtPageIndex(starts)
        suspend fun build(length: Long, next: suspend (Long) -> Long): TxtPageIndex {
            require(length > 0)
            var starts = LongArray(1024)
            var count = 0
            var offset = 0L
            while (offset < length) {
                currentCoroutineContext().ensureActive()
                check(count < MAX_PAGES) { "Page index limit" }
                if (count == starts.size) starts = starts.copyOf(minOf(starts.size * 2, MAX_PAGES))
                starts[count++] = offset
                val end = next(offset)
                check(end > offset && end <= length)
                offset = end
                yield()
            }
            return TxtPageIndex(starts.copyOf(count))
        }
    }
}

/** Bounded, checksum-verified disk cache for computed TXT page start offsets (derived cache only). */
internal class TxtPageIndexCache(private val directory: File) {
    fun read(key: String, expectedLength: Long): TxtPageIndex? {
        if (!key.matches(KEY_REGEX) || expectedLength <= 0L) return null
        val file = File(directory, "$key.idx")
        if (!file.isFile) return null
        return try {
            val maxFileBytes = 20L + TxtPageIndex.MAX_PAGES.toLong() * 8L + 32L
            if (file.length() !in 60L..maxFileBytes) {
                file.delete()
                return null
            }
            DataInputStream(file.inputStream().buffered()).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                val length = input.readLong()
                val count = input.readInt()
                if (magic != MAGIC || version != VERSION || length != expectedLength ||
                    count !in 1..TxtPageIndex.MAX_PAGES || file.length() != 20L + count.toLong() * 8L + 32L
                ) {
                    file.delete()
                    return null
                }
                val digest = MessageDigest.getInstance("SHA-256")
                val header = ByteBuffer.allocate(20).putInt(magic).putInt(version).putLong(length).putInt(count).array()
                digest.update(header)
                val starts = LongArray(count)
                val row = ByteBuffer.allocate(8)
                var prev = -1L
                for (i in 0 until count) {
                    val value = input.readLong()
                    if ((i == 0 && value != 0L) || (i > 0 && value <= prev) || value >= expectedLength) {
                        file.delete()
                        return null
                    }
                    prev = value
                    starts[i] = value
                    row.clear()
                    row.putLong(value)
                    digest.update(row.array())
                }
                val storedSha = ByteArray(32)
                input.readFully(storedSha)
                if (input.read() != -1 || !storedSha.contentEquals(digest.digest())) {
                    file.delete()
                    return null
                }
                file.setLastModified(System.currentTimeMillis())
                TxtPageIndex.fromValidatedStarts(starts)
            }
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    fun write(key: String, length: Long, index: TxtPageIndex) {
        if (!key.matches(KEY_REGEX) || length <= 0L) return
        val starts = index.pageStarts()
        if (starts.isEmpty() || starts.size > TxtPageIndex.MAX_PAGES) return
        if (!directory.mkdirs() && !directory.isDirectory) return
        val destination = File(directory, "$key.idx")
        val temporary = File(directory, "$key-${UUID.randomUUID()}.tmp")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val header = ByteBuffer.allocate(20).putInt(MAGIC).putInt(VERSION).putLong(length).putInt(starts.size).array()
            digest.update(header)
            val row = ByteBuffer.allocate(8)
            DataOutputStream(temporary.outputStream().buffered()).use { output ->
                output.write(header)
                for (value in starts) {
                    row.clear()
                    row.putLong(value)
                    val bytes = row.array()
                    digest.update(bytes)
                    output.write(bytes)
                }
                output.write(digest.digest())
            }
            if (!temporary.renameTo(destination)) temporary.delete()
            trimOldEntries()
        } catch (_: Exception) {
            temporary.delete()
        }
    }

    private fun trimOldEntries() {
        val entries = directory.listFiles { f -> f.isFile && f.name.endsWith(".idx") }?.sortedByDescending { it.lastModified() }
            ?: return
        if (entries.size > MAX_CACHED_FILES) {
            entries.drop(MAX_CACHED_FILES).forEach { it.delete() }
        }
    }

    companion object {
        private const val MAGIC = 0x42525049 // "BRPI"
        private const val VERSION = 1
        internal const val MAX_CACHED_FILES = 24
        private val KEY_REGEX = Regex("[0-9a-f]{64}")

        fun cacheKey(vararg parts: Any): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (part in parts) {
                digest.update(part.toString().toByteArray(Charsets.UTF_8))
                digest.update(0)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/** Bounded rolling UTF-16 read window (at most 65,536 code units) for sequential page counting. */
internal class BoundedTxtWindowReader(
    private val length: Long,
    private val source: suspend (Long, Int) -> String,
    private val chunkUnits: Int = MAX_WINDOW_UNITS,
) {
    private var windowStart = 0L
    private var window = ""

    init {
        require(length >= 0)
        require(chunkUnits in 1..MAX_WINDOW_UNITS)
    }

    suspend fun read(start: Long, maxUnits: Int): String {
        require(maxUnits in 1..MAX_WINDOW_UNITS && start in 0..length)
        val needed = minOf(maxUnits.toLong(), length - start).toInt()
        if (needed == 0) return ""
        val windowEnd = windowStart + window.length
        val coversEof = windowEnd == length
        val covered = start >= windowStart && (start + needed <= windowEnd || (coversEof && start < windowEnd))
        if (!covered) {
            val fetch = minOf(maxOf(chunkUnits, needed).toLong(), length - start).toInt()
            windowStart = start
            window = source(start, fetch)
            check(window.isNotEmpty())
        }
        val localStart = (start - windowStart).toInt()
        val available = minOf(needed, window.length - localStart)
        var end = localStart + available
        if (end > localStart && window[end - 1].isHighSurrogate()) end--
        return window.substring(localStart, end)
    }

    companion object {
        const val MAX_WINDOW_UNITS = 65_536
    }
}

@Composable
fun txtPageLabel(controller: TxtReaderController, state: TxtReaderState, style: TextStyle, viewport: IntSize): String {
    val resolver = LocalFontFamilyResolver.current
    val font = resolver.resolve(style.fontFamily, fontWeight = style.fontWeight ?: androidx.compose.ui.text.font.FontWeight.Normal).value
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val configuration = LocalConfiguration.current
    val localeTags = configuration.locales.toLanguageTags()
    val length = state.cache.committedLength.takeIf { state.cache.complete } ?: 0L
    val countMutex = remember(controller) { Mutex() }
    val indexCache = remember(controller) { TxtPageIndexCache(File(controller.cacheDir, "page-index")) }
    val cacheKey = remember(
        controller.book.currentRevision,
        length,
        state.settings.font,
        state.settings.customFontId,
        state.settings.effectiveFontWeight,
        state.settings.fontSizeSp,
        state.settings.lineHeight,
        state.settings.letterSpacingEm,
        viewport,
        density.density,
        density.fontScale,
        localeTags,
        direction,
    ) {
        TxtPageIndexCache.cacheKey(
            "compose-1.9.3-page-1",
            controller.book.currentRevision.orEmpty(),
            length,
            state.settings.font.name,
            state.settings.customFontId.orEmpty(),
            state.settings.effectiveFontWeight,
            state.settings.fontSizeSp.toBits(),
            state.settings.lineHeight.toBits(),
            state.settings.letterSpacingEm.toBits(),
            viewport.width,
            viewport.height,
            density.density.toBits(),
            density.fontScale.toBits(),
            localeTags,
            direction.name,
        )
    }
    val layoutStyle = remember(style) { style.copy(color = androidx.compose.ui.graphics.Color.Unspecified) }
    val result by produceState<Pair<TxtPageIndex?, Boolean>>(null to false, controller,
        listOf(length, layoutStyle, viewport, density, direction, font, cacheKey)) {
        withContext(Dispatchers.Main.immediate) {
            value = null to false
            if (length == 0L || viewport.width <= 0 || viewport.height <= 0) return@withContext
            try {
                // Fast disk cache hit on reopen / returning to previous typography (0ms CPU).
                val cached = withContext(Dispatchers.IO) { indexCache.read(cacheKey, length) }
                if (cached != null) {
                    value = cached to false
                    return@withContext
                }
                // Let the visible page + adjacent prefetch settle before running full-book pagination.
                delay(150)
                // Serialize per controller so rapid typography changes cancel cleanly instead of
                // stacking overlapping background measurers, and reuse one bounded sequential window.
                val index = countMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    withContext(Dispatchers.Default) {
                        val measurer = TextMeasurer(resolver, density, direction, cacheSize = 0)
                        val reader = BoundedTxtWindowReader(length, controller::rangeForIndex)
                        val engine = TxtPageEngine(length, viewport.height, reader::read) { text ->
                            measurer.measure(AnnotatedString(text), layoutStyle, constraints = Constraints(maxWidth = viewport.width))
                        }
                        TxtPageIndex.build(length) { engine.nextRange(it).end }
                    }
                }
                withContext(Dispatchers.IO) { indexCache.write(cacheKey, length, index) }
                value = index to false
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { value = null to true }
        }
    }
    val index = result.first
    return when {
        index != null -> "${index.pageAt(state.stableOffset ?: state.targetOffset)} / ${index.total} 쪽"
        result.second -> "쪽수 계산 불가"
        else -> "쪽수 계산 중"
    }
}
