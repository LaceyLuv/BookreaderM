package org.bookreader.mobile.reader

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TxtPageEngineTest {
    @get:Rule val compose = createComposeRule()

    @Test fun actualMeasurementCoversLongParagraphsBlankLinesAndEmojiWithoutDrift() = runBlocking {
        lateinit var measurer: TextMeasurer
        compose.setContent { MaterialTheme { measurer = rememberTextMeasurer(cacheSize = 4) } }
        compose.waitForIdle()
        val style = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 18.sp, lineHeight = 29.sp)
        val cases = listOf("가".repeat(131_072), "x".repeat(1_048_576),
            ("한글 😀 e\u0301 👨‍👩‍👧‍👦\n\n  공백과 끝\n").repeat(1_000))
        for (body in cases) {
            var largestRead = 0
            val engine = TxtPageEngine(body.length.toLong(), 800, { start, count ->
                largestRead = maxOf(largestRead, count)
                body.substring(start.toInt(), minOf(body.length, start.toInt() + count))
            }, { text -> measurer.measure(AnnotatedString(text), style, constraints = Constraints(maxWidth = 700)) })
            var offset = 0L
            val digest = MessageDigest.getInstance("SHA-256")
            var pages = 0
            while (offset < body.length) {
                val page = engine.next(offset)
                assertEquals(offset, page.range.start)
                assertEquals(body.substring(offset.toInt(), page.range.end.toInt()), page.text)
                assertFalse(page.text.first().isLowSurrogate())
                assertFalse(page.text.last().isHighSurrogate())
                digest.update(page.text.toByteArray(Charsets.UTF_16LE))
                offset = page.range.end
                pages++
            }
            assertTrue(pages > 1)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_16LE)), digest.digest())
            assertTrue(largestRead <= 65_536)
            // A random regional start and 100 forward/back pairs must reuse identical boundaries.
            for (region in 1..20) {
                var start = body.length * region / 22
                while (body[start].isLowSurrogate()) start++
                val first = engine.next(start.toLong())
                val second = engine.next(first.range.end)
                repeat(5) {
                    assertEquals(first, engine.previous(second.range.start))
                    assertEquals(second, engine.next(first.range.end))
                }
            }
            assertEquals(body.length.toLong(), engine.previous(body.length.toLong()).range.end)
        }
    }

    @Test fun pageIndexWithBoundedWindowMatchesEngineBoundariesExactly() = runBlocking {
        lateinit var measurer: TextMeasurer
        compose.setContent { MaterialTheme { measurer = rememberTextMeasurer(cacheSize = 0) } }
        compose.waitForIdle()
        val style = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 18.sp, lineHeight = 29.sp)
        val koreanBook = buildString {
            for (line in 0 until 1_500) {
                if (line != 0) append('\n')
                append("reader-pages 본문 ").append(line.toString().padStart(5, '0'))
                    .append(" · 읽기 위치와 줄바꿈을 검증하는 자체 생성 문장입니다.")
            }
        }
        val cases = listOf(
            "가".repeat(131_072),
            ("한글 😀 e\u0301 👨‍👩‍👧‍👦\n\n  공백과 끝\n").repeat(1_000),
            koreanBook,
        )
        for (body in cases) {
            val expectedStarts = mutableListOf<Long>()
            val reference = TxtPageEngine(body.length.toLong(), 800, { start, count ->
                val raw = body.substring(start.toInt(), minOf(body.length, start.toInt() + count))
                if (raw.lastOrNull()?.isHighSurrogate() == true) raw.dropLast(1) else raw
            }, adaptiveBudget = false) { text ->
                measurer.measure(AnnotatedString(text), style, constraints = Constraints(maxWidth = 700))
            }
            var offset = 0L
            while (offset < body.length) {
                expectedStarts += offset
                offset = reference.next(offset).range.end
            }

            var sourceReads = 0
            var largestRead = 0
            val windowReader = BoundedTxtWindowReader(body.length.toLong(), { start, count ->
                sourceReads++
                largestRead = maxOf(largestRead, count)
                val raw = body.substring(start.toInt(), minOf(body.length, start.toInt() + count))
                if (raw.lastOrNull()?.isHighSurrogate() == true) raw.dropLast(1) else raw
            })
            val indexedEngine = TxtPageEngine(body.length.toLong(), 800, windowReader::read) { text ->
                measurer.measure(AnnotatedString(text), style, constraints = Constraints(maxWidth = 700))
            }
            val index = TxtPageIndex.build(body.length.toLong()) { indexedEngine.nextRange(it).end }

            assertEquals(expectedStarts.size, index.total)
            assertArrayEquals(expectedStarts.toLongArray(), index.pageStarts())
            assertTrue(largestRead <= BoundedTxtWindowReader.MAX_WINDOW_UNITS)
            val maxExpectedReads = (body.length / BoundedTxtWindowReader.MAX_WINDOW_UNITS) + 3
            assertTrue("Expected <= $maxExpectedReads bounded reads, got $sourceReads", sourceReads <= maxExpectedReads)
        }
    }

    @Test fun prefetchedPagesHitCacheWithoutExtraReadsAndPreserveExactBoundaries() = runBlocking {
        lateinit var measurer: TextMeasurer
        compose.setContent { MaterialTheme { measurer = rememberTextMeasurer(cacheSize = 8) } }
        compose.waitForIdle()
        val style = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 18.sp, lineHeight = 29.sp)
        val body = buildString {
            for (line in 0 until 400) {
                if (line != 0) append('\n')
                append("prefetch-page ").append(line.toString().padStart(4, '0'))
                    .append(" · 빠른 페이지 전환 캐시와 앞뒤 경계 일치를 검증합니다.")
            }
        }
        var reads = 0
        val engine = TxtPageEngine(body.length.toLong(), 800, { start, count ->
            reads++
            body.substring(start.toInt(), minOf(body.length, start.toInt() + count))
        }) { text ->
            measurer.measure(AnnotatedString(text), style, constraints = Constraints(maxWidth = 700))
        }

        val p0 = engine.next(0)
        assertFalse(p0.overflowsVertical)
        engine.prefetchAround(p0)
        val readsAfterP0 = reads

        val peek1 = engine.peekPage(p0.range.end)
        assertNotNull(peek1)
        val p1 = engine.next(p0.range.end)
        assertEquals(peek1, p1)
        assertEquals(p0.range.end, p1.range.start)
        assertFalse(p1.overflowsVertical)
        assertEquals("Prefetched next page must not trigger extra disk reads", readsAfterP0, reads)

        val peek2 = engine.peekPage(p1.range.end)
        assertNotNull(peek2)
        val p2 = engine.next(p1.range.end)
        assertEquals(peek2, p2)
        assertEquals("Second prefetched page ahead must hit cache", readsAfterP0, reads)

        engine.prefetchAround(p1)
        val readsAfterP1Prefetch = reads
        assertEquals(p0, engine.peekPrevious(p1.range.start))
        assertEquals(p0, engine.previous(p1.range.start))
        assertEquals("Prefetched previous page must hit cache", readsAfterP1Prefetch, reads)
    }

    @Test fun singlePassMeasurementAndLayoutCacheKeepExactBoundaries() = runBlocking {
        lateinit var measurer: TextMeasurer
        compose.setContent { MaterialTheme { measurer = rememberTextMeasurer(cacheSize = 0) } }
        compose.waitForIdle()
        val style = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 18.sp, lineHeight = 29.sp)
        val body = buildString {
            for (line in 0 until 240) {
                if (line != 0) append('\n')
                append("single-pass ").append(line.toString().padStart(4, '0'))
                    .append(" · 한 번의 측정으로 페이지 경계와 레이아웃 캐시를 함께 확보합니다.")
            }
        }
        var measureCalls = 0
        val engine = TxtPageEngine(body.length.toLong(), 800, { start, count ->
            body.substring(start.toInt(), minOf(body.length, start.toInt() + count))
        }) { text ->
            measureCalls++
            measurer.measure(AnnotatedString(text), style, constraints = Constraints(maxWidth = 700))
        }

        val p0 = engine.next(0)
        val callsAfterP0 = measureCalls
        assertNotNull("Page layout must be cached on first measurement", engine.peekLayout(p0.range.start))

        // Adaptive budget has converged; subsequent next() calls must measure at most once per page.
        val p1 = engine.next(p0.range.end)
        val callsForP1 = measureCalls - callsAfterP0
        assertEquals("Single-pass next() must not measure the same page twice", 1, callsForP1)
        val l1 = requireNotNull(engine.peekLayout(p1.range.start))
        assertTrue(l1.lineCount >= p1.lines)
        assertEquals(p1.text.length, l1.getLineEnd(p1.lines - 1, visibleEnd = false))

        val p2 = engine.next(p1.range.end)
        assertEquals("Second steady-state page must also measure once", 1, measureCalls - callsAfterP0 - callsForP1)
        assertNotNull(engine.peekLayout(p2.range.start))
    }
}
