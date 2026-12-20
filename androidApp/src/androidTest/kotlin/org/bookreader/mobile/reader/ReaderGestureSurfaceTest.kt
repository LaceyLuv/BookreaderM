package org.bookreader.mobile.reader

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ReaderGestureSurfaceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun doubleTapOpensSettingsOnceWithoutSingleTap() {
        var taps = 0
        var opens = 0
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag("surface").readerGestures(
                true, true, { taps++ }, { opens++ }, {}, enableDoubleTap = true))
        }
        compose.onNodeWithTag("surface").performTouchInput { doubleClick(center) }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertEquals(1, opens); assertEquals(0, taps) }
    }

    @Test fun longPressOnlyOpensOnMarginWithoutFollowUpTap() {
        var taps = 0
        var opens = 0
        var doubles = 0
        val hit = ReaderTextHit()
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag("surface").readerGestures(
                true, true, { taps++ }, { doubles++ }, {},
                onLongPress = { opens++ }, enableDoubleTap = false, enableLongPress = true,
                onTouchStart = { hit.blocked = false }, isLongPressBlocked = { hit.blocked },
            )) {
                SelectionContainer(modifier = Modifier.align(androidx.compose.ui.Alignment.Center).trackReaderText(hit)) {
                    Text("선택 가능한 본문", Modifier.testTag("body"))
                }
            }
        }
        val surface = compose.onNodeWithTag("surface")
        surface.performTouchInput { longClick(Offset(2f, centerY)) }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertEquals(1, opens); assertEquals(0, taps) }
        surface.performTouchInput { doubleClick(Offset(2f, centerY)) }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertEquals(0, doubles); assertEquals(1, opens) }
        compose.onNodeWithTag("body").performTouchInput { longClick(center) }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertTrue(hit.blocked); assertEquals(1, opens) }
    }

    @Test fun shortLineTrailingSpaceOpensSettings() = checkTextHold(expectBlocked = false) {
        Offset((it.getLineRight(0) + it.size.width) / 2f, it.getBoundingBox(0).center.y)
    }

    @Test fun emptyLineOpensSettings() = checkTextHold(expectBlocked = false) {
        Offset(it.size.width / 2f, (it.getLineTop(1) + it.getLineBottom(1)) / 2f)
    }

    @Test fun spaceBelowLastLineOpensSettings() = checkTextHold(expectBlocked = false) {
        Offset(it.size.width / 2f, (it.getLineBottom(it.lineCount - 1) + it.size.height) / 2f)
    }

    @Test fun visibleGlyphKeepsSelectionPriority() = checkTextHold(expectBlocked = true) {
        it.getBoundingBox(0).center
    }

    private fun checkTextHold(expectBlocked: Boolean, position: (TextLayoutResult) -> Offset) {
        val hit = ReaderTextHit()
        var layout: TextLayoutResult? = null
        var opens = 0
        var taps = 0
        compose.setContent {
            Box(Modifier.fillMaxSize().readerGestures(
                true, true, { taps++ }, {}, {},
                onLongPress = { opens++ }, enableDoubleTap = false, enableLongPress = true,
                onTouchStart = { hit.blocked = false }, isLongPressBlocked = { hit.blocked },
            )) {
                SelectionContainer(modifier = Modifier.trackReaderText(hit) { layout }) {
                    Text("본문\n\n다음 줄", Modifier.fillMaxSize().testTag("body"), onTextLayout = { layout = it })
                }
            }
        }
        val point = compose.runOnIdle { position(requireNotNull(layout)) }
        compose.onNodeWithTag("body").performTouchInput { longClick(point) }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle {
            assertEquals(expectBlocked, hit.blocked)
            assertEquals(if (expectBlocked) 0 else 1, opens)
            assertEquals(0, taps)
        }
    }

    @Test fun repeatedSideAndCenterTapsUseCurrentCallbacksIncludingOuterEdge() {
        var page by mutableIntStateOf(5)
        var visible by mutableStateOf(false)
        compose.setContent {
            val renderedPage = page
            val renderedVisible = visible
            Box(Modifier.fillMaxSize().testTag("surface").readerGestures(true, true,
                { if (it < .25f) page = renderedPage - 1 else if (it > .75f) page = renderedPage + 1 else visible = !renderedVisible },
                {}, { page = renderedPage + it })) {
                SelectionContainer { Text("선택 가능한 본문 ".repeat(500), Modifier.fillMaxSize()) }
            }
        }
        fun tap(x: Float) {
            compose.onNodeWithTag("surface").performTouchInput { click(Offset(width * x, height * .4f)) }
            compose.mainClock.advanceTimeBy(400); compose.waitForIdle()
        }
        tap(.98f); tap(.85f); tap(.85f)
        compose.runOnIdle { assertEquals(8, page) }
        tap(.02f)
        compose.runOnIdle { assertEquals(7, page) }
        tap(.5f)
        compose.runOnIdle { assertTrue(visible); assertEquals(7, page) }
        tap(.5f)
        compose.runOnIdle { assertFalse(visible); assertEquals(7, page) }
    }

    @Test fun longPressSelectionCancelledTouchesAndSystemEdgeSwipesNeverTurnPages() {
        var actions = 0
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag("surface").readerGestures(true, true,
                { actions++ }, { actions++ }, { actions++ })) {
                SelectionContainer { Text("길게 눌러 선택할 수 있는 본문 ".repeat(500), Modifier.fillMaxSize()) }
            }
        }
        compose.onNodeWithTag("surface").performTouchInput { longClick(Offset(width * .8f, height * .4f)) }
        compose.mainClock.advanceTimeBy(400)
        compose.runOnIdle { assertEquals(0, actions) }
        compose.onNodeWithTag("surface").performTouchInput { down(center); cancel() }
        compose.onNodeWithTag("surface").performTouchInput { swipe(Offset(1f, centerY), Offset(width * .8f, centerY), 200) }
        compose.onNodeWithTag("surface").performTouchInput {
            down(0, Offset(width * .4f, centerY)); down(1, Offset(width * .6f, centerY))
            moveTo(0, Offset(width * .2f, centerY)); moveTo(1, Offset(width * .8f, centerY)); up(0); up(1)
        }
        compose.mainClock.advanceTimeBy(400)
        compose.runOnIdle { assertEquals(0, actions) }
    }

    @Test fun horizontalSwipesTurnPagesInBothDirectionsEvenAtRelaxedSpeedAndNaturalAngle() {
        var page by mutableIntStateOf(5)
        val dragHistory = mutableListOf<Float>()
        compose.setContent {
            val renderedPage = page
            Box(
                Modifier
                    .fillMaxSize()
                    .testTag("surface")
                    .readerGestures(
                        enabled = true,
                        pageMode = true,
                        onTap = {},
                        onDoubleTap = {},
                        onPage = { page = renderedPage + it },
                        onDragOffset = { dragHistory += it },
                    ),
            ) {
                SelectionContainer { Text("좌우 스와이프 본문 ".repeat(500), Modifier.fillMaxSize()) }
            }
        }
        compose.onNodeWithTag("surface").performTouchInput {
            swipe(
                start = Offset(width * .78f, height * .42f),
                end = Offset(width * .28f, height * .56f),
                durationMillis = 550L,
            )
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(6, page)
            assertTrue("Expected negative drag preview during next-page swipe", dragHistory.any { it < -10f })
            assertEquals(0f, dragHistory.last(), 0.001f)
        }
        dragHistory.clear()
        compose.onNodeWithTag("surface").performTouchInput {
            swipe(
                start = Offset(width * .22f, height * .54f),
                end = Offset(width * .72f, height * .44f),
                durationMillis = 550L,
            )
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(5, page)
            assertTrue("Expected positive drag preview during previous-page swipe", dragHistory.any { it > 10f })
            assertEquals(0f, dragHistory.last(), 0.001f)
        }
    }
}
