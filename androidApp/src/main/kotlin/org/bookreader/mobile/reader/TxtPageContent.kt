package org.bookreader.mobile.reader

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bookreader.mobile.settings.PageTransition
import kotlin.math.abs
import kotlin.math.roundToInt

/** Style includes font/size/line/letter/locale/break/hyphenation/font-padding policy (color excluded). */
private data class TxtPageLayoutKey(
    val revision: String, val engine: String = "compose-1.9.3-page-1",
    val style: TextStyle, val resolvedFont: Any, val density: Float, val fontScale: Float,
    val viewport: IntSize, val margin: Int, val locale: String,
    val direction: androidx.compose.ui.unit.LayoutDirection,
)
private data class LoadedPage(val engine: TxtPageEngine, val generation: Int, val page: TxtMeasuredPage)
private data class ActivePageSlide(
    val outgoing: TxtMeasuredPage,
    val outgoingLayout: TextLayoutResult,
    val incoming: TxtMeasuredPage,
    val incomingLayout: TextLayoutResult,
    val direction: Int,
)

/** Synchronous callback bridge so page turns bypass extra screen recomposition and 1-frame effect hops. */
class TxtPageTurnBridge {
    internal var handler: ((Int) -> Unit)? = null
    fun turn(direction: Int) { handler?.invoke(direction) }
}

private fun DrawScope.drawCachedPage(
    page: TxtMeasuredPage,
    layout: TextLayoutResult,
    textColor: Color,
    backgroundColor: Color,
    offsetX: Float,
) {
    translate(left = offsetX) {
        drawRect(color = backgroundColor, size = size)
        val lastLine = (page.lines - 1).coerceIn(0, (layout.lineCount - 1).coerceAtLeast(0))
        val clipBottom = minOf(size.height, layout.getLineBottom(lastLine))
        clipRect(left = 0f, top = 0f, right = size.width, bottom = clipBottom) {
            drawText(textLayoutResult = layout, color = textColor)
        }
    }
}

@Composable
fun TxtPageContent(
    controller: TxtReaderController,
    state: TxtReaderState,
    style: TextStyle,
    backgroundColor: Color,
    modifier: Modifier = Modifier,
    turnBridge: TxtPageTurnBridge? = null,
    highlights: List<org.bookreader.mobile.annotation.TxtAnnotation> = emptyList(),
    dragOffsetPx: () -> Float = { 0f },
    selectionModifier: (() -> TextLayoutResult?) -> Modifier = { Modifier },
    onAvailability: (Boolean, Boolean) -> Unit = { _, _ -> },
) {
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val fontResolver = LocalFontFamilyResolver.current
    val layoutStyle = remember(style) { style.copy(color = Color.Unspecified) }
    val font = fontResolver.resolve(layoutStyle.fontFamily, fontWeight = layoutStyle.fontWeight ?: androidx.compose.ui.text.font.FontWeight.Normal).value
    val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
    var size by remember(controller) { mutableStateOf(IntSize.Zero) }
    val key = TxtPageLayoutKey(
        requireNotNull(controller.book.currentRevision),
        style = layoutStyle,
        resolvedFont = font,
        density = density.density,
        fontScale = density.fontScale,
        viewport = size,
        margin = state.settings.marginDp,
        locale = configuration.locales.toLanguageTags(),
        direction = direction,
    )
    val engineLength = if (state.cache.knownLength && state.cache.committedLength > 0L) {
        state.cache.committedLength
    } else {
        0L
    }
    val engine = remember(key, engineLength) {
        if (size.width > 0 && size.height > 0 && engineLength > 0L) {
            val engineMeasurer = TextMeasurer(fontResolver, density, direction, cacheSize = 8)
            TxtPageEngine(engineLength, size.height, controller::range) { text ->
                engineMeasurer.measure(AnnotatedString(text), layoutStyle, constraints = Constraints(maxWidth = size.width))
            }
        } else {
            null
        }
    }
    val latestEngine by rememberUpdatedState(engine)
    val scope = rememberCoroutineScope()
    var activeSlide by remember(engine) { mutableStateOf<ActivePageSlide?>(null) }
    val slideOffset = remember(engine) { Animatable(0f) }
    var slideJob by remember(engine) { mutableStateOf<Job?>(null) }
    var turnJob by remember(engine) { mutableStateOf<Job?>(null) }
    var prefetchTick by remember(engine) { mutableIntStateOf(0) }

    DisposableEffect(engine) {
        onDispose {
            slideJob?.cancel()
            turnJob?.cancel()
            activeSlide = null
        }
    }

    LaunchedEffect(key) {
        if (size.width > 0 && size.height > 0) controller.beginReflow()
    }
    val generation = state.restoreGeneration
    val cached = remember(engine, generation, state.targetOffset, state.cache.committedLength, prefetchTick) {
        val active = engine ?: return@remember null
        val hit = if (state.targetOffset == state.cache.committedLength) {
            active.peekPrevious(state.targetOffset)
        } else {
            active.peekPage(state.targetOffset)
        }
        hit?.let { LoadedPage(active, generation, it) }
    }
    val asyncLoaded by produceState<LoadedPage?>(null, engine, generation, state.targetOffset) {
        if (cached != null) {
            withContext(Dispatchers.Main.immediate) { value = cached }
            return@produceState
        }
        val active = engine ?: return@produceState
        val loaded = try {
            withContext(Dispatchers.Default) {
                val page = if (state.targetOffset == state.cache.committedLength) {
                    active.previous(state.targetOffset)
                } else {
                    active.next(state.targetOffset)
                }
                LoadedPage(active, generation, page)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            withContext(Dispatchers.Main.immediate) { controller.contentReadFailed() }
            return@produceState
        }
        withContext(Dispatchers.Main.immediate) { value = loaded }
    }
    val visible = (cached ?: asyncLoaded)?.takeIf { it.engine === engine }
    val page = visible?.page
    LaunchedEffect(engine, page?.range) {
        val active = engine ?: return@LaunchedEffect
        val current = page ?: return@LaunchedEffect
        try {
            withContext(Dispatchers.Default) { active.prefetchAround(current) }
            prefetchTick++
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Prefetch is best-effort; an explicit navigation will surface any real read error.
        }
    }

    val prevPage = remember(engine, page?.range?.start, prefetchTick) {
        val start = page?.range?.start ?: return@remember null
        if (start > 0) engine?.peekPrevious(start) else null
    }
    val nextPage = remember(engine, page?.range?.end, state.cache.committedLength, prefetchTick) {
        val end = page?.range?.end ?: return@remember null
        if (end < state.cache.committedLength) engine?.peekPage(end) else null
    }
    val prevLayout = remember(engine, prevPage?.range?.start, prefetchTick) {
        prevPage?.let { engine?.peekLayout(it.range.start) }
    }
    val nextLayout = remember(engine, nextPage?.range?.start, prefetchTick) {
        nextPage?.let { engine?.peekLayout(it.range.start) }
    }

    var measuredGeneration by remember(engine) { mutableIntStateOf(-1) }
    var lastVerifiedPage by remember(engine, layoutStyle) { mutableStateOf<TxtMeasuredPage?>(null) }
    LaunchedEffect(engine, layoutStyle, page, generation, state.phase) {
        if (page != null && lastVerifiedPage == page &&
            state.phase in setOf(TxtReaderPhase.RESTORING, TxtReaderPhase.REFLOWING)
        ) {
            measuredGeneration = generation
        }
    }
    LaunchedEffect(measuredGeneration, generation) {
        if (measuredGeneration == generation) controller.restored(generation)
    }

    val canPrevious = state.phase == TxtReaderPhase.READY && (page?.range?.start ?: 0) > 0
    val canNext = state.phase == TxtReaderPhase.READY && page != null && page.range.end < state.cache.committedLength
    SideEffect { onAvailability(canPrevious, canNext) }

    val latestVisible by rememberUpdatedState(visible)
    val latestSize by rememberUpdatedState(size)
    val latestDragOffset by rememberUpdatedState(dragOffsetPx)

    fun commitPageSwitch(
        active: TxtPageEngine,
        outgoing: TxtMeasuredPage,
        incoming: TxtMeasuredPage,
        dir: Int,
        initialDrag: Float,
    ) {
        val currentState = controller.state.value
        val transition = currentState.settings.pageTransition
        val widthPx = latestSize.width
        val outLayout = active.peekLayout(outgoing.range.start)
        val inLayout = active.peekLayout(incoming.range.start)
        if (currentState.phase == TxtReaderPhase.READY &&
            transition == PageTransition.SLIDE &&
            widthPx > 0 &&
            outLayout != null &&
            inLayout != null
        ) {
            val targetPx = -dir * widthPx.toFloat()
            val clampedStart = if (dir > 0) {
                initialDrag.coerceIn(-widthPx.toFloat(), 0f)
            } else {
                initialDrag.coerceIn(0f, widthPx.toFloat())
            }
            val remainingFraction = (abs(targetPx - clampedStart) / widthPx.toFloat()).coerceIn(0.2f, 1f)
            val durationMs = (120f * remainingFraction).roundToInt().coerceIn(40, 120)
            val slide = ActivePageSlide(outgoing, outLayout, incoming, inLayout, dir)
            activeSlide = slide
            slideJob?.cancel()
            slideJob = scope.launch(Dispatchers.Main.immediate) {
                try {
                    slideOffset.snapTo(clampedStart)
                    slideOffset.animateTo(targetPx, tween(durationMs, easing = FastOutSlowInEasing))
                    if (latestEngine === active) {
                        if (controller.advancePage(incoming.range.start) == null) {
                            controller.navigateTo(incoming.range.start)
                        }
                    }
                } finally {
                    if (activeSlide === slide) {
                        activeSlide = null
                        slideOffset.snapTo(0f)
                    }
                }
            }
        } else {
            if (controller.advancePage(incoming.range.start) == null) {
                controller.navigateTo(incoming.range.start)
            }
        }
    }

    DisposableEffect(turnBridge, engine) {
        val bridge = turnBridge
        if (bridge != null) {
            bridge.handler = { dir ->
                val active = latestEngine
                if (active != null && dir != 0) {
                    val initialDrag = latestDragOffset()
                    // If a slide animation is already in flight, settle it immediately so rapid taps/swipes never drop.
                    val inFlight = activeSlide
                    val basePage = if (inFlight != null) {
                        slideJob?.cancel()
                        activeSlide = null
                        controller.advancePage(inFlight.incoming.range.start)
                        inFlight.incoming
                    } else {
                        latestVisible?.page
                    }
                    val currentState = controller.state.value
                    val phase = currentState.phase
                    if (basePage != null && (phase == TxtReaderPhase.READY || phase == TxtReaderPhase.REFLOWING)) {
                        val cachedTarget = when {
                            dir > 0 && basePage.range.end < currentState.cache.committedLength ->
                                active.peekPage(basePage.range.end)
                            dir < 0 && basePage.range.start > 0 ->
                                active.peekPrevious(basePage.range.start)
                            else -> null
                        }
                        if (cachedTarget != null) {
                            commitPageSwitch(active, basePage, cachedTarget, if (dir < 0) -1 else 1, initialDrag)
                        } else if ((dir > 0 && basePage.range.end < currentState.cache.committedLength) ||
                            (dir < 0 && basePage.range.start > 0)
                        ) {
                            val expectedGen = currentState.restoreGeneration
                            turnJob?.cancel()
                            turnJob = scope.launch(Dispatchers.Main.immediate) {
                                try {
                                    val computed = withContext(Dispatchers.Default) {
                                        if (dir > 0) active.next(basePage.range.end)
                                        else active.previous(basePage.range.start)
                                    }
                                    if (latestEngine === active && controller.state.value.restoreGeneration == expectedGen) {
                                        commitPageSwitch(active, basePage, computed, if (dir < 0) -1 else 1, initialDrag)
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    controller.contentReadFailed()
                                }
                            }
                        }
                    }
                }
            }
        }
        onDispose {
            if (bridge != null) bridge.handler = null
        }
    }

    Column(modifier) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .testTag("reader_page_viewport")
                .onSizeChanged { size = it },
        ) {
            visible?.let { prepared ->
                val displayed = prepared.page
                val highlightedText = remember(displayed.range, displayed.text, highlights) {
                    highlightedTxt(displayed.range.start, displayed.text, highlights)
                }
                // Very large accessibility fonts may exceed the viewport even for one line.
                // Attach verticalScroll only on genuinely overflowing pages so normal pages
                // never allocate scroll state or interfere with horizontal page-turn swipes.
                val overflowScroll = if (displayed.overflowsVertical) {
                    Modifier.verticalScroll(rememberScrollState())
                } else {
                    Modifier
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val slide = activeSlide
                            if (slide != null) {
                                alpha = 0f
                                translationX = 0f
                            } else {
                                alpha = 1f
                                val raw = dragOffsetPx()
                                translationX = when {
                                    raw > 0f && prevPage == null -> 0f
                                    raw < 0f && nextPage == null -> 0f
                                    else -> raw
                                }
                            }
                        },
                ) {
                    key(engine) {
                        var verifiedLayout by remember(displayed.text, displayed.lines) {
                            mutableStateOf<TextLayoutResult?>(null)
                        }
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(
                                highlightedText,
                                style = style,
                                maxLines = displayed.lines,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(overflowScroll)
                                    .then(selectionModifier { verifiedLayout })
                                    .testTag("reader_page"),
                                onTextLayout = { actual ->
                                    if (latestEngine !== prepared.engine) return@Text
                                    if (actual.lineCount == displayed.lines &&
                                        actual.getLineEnd(actual.lineCount - 1, visibleEnd = false) == displayed.text.length
                                    ) {
                                        verifiedLayout = actual
                                        lastVerifiedPage = displayed
                                        if (controller.state.value.restoreGeneration == prepared.generation) {
                                            measuredGeneration = prepared.generation
                                        }
                                    } else {
                                        verifiedLayout = null
                                        if (controller.state.value.restoreGeneration == prepared.generation) {
                                            controller.restoreFailed()
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // Real-time GPU adjacent page peek during horizontal finger drag (zero recomposition).
            if (activeSlide == null && (prevLayout != null || nextLayout != null)) {
                Canvas(Modifier.fillMaxSize()) {
                    val raw = dragOffsetPx()
                    if (abs(raw) <= 0.5f) return@Canvas
                    if (raw < 0f && nextPage != null && nextLayout != null) {
                        drawCachedPage(nextPage, nextLayout, style.color, backgroundColor, size.width + raw)
                    } else if (raw > 0f && prevPage != null && prevLayout != null) {
                        drawCachedPage(prevPage, prevLayout, style.color, backgroundColor, -size.width + raw)
                    }
                }
            }

            // Seamless GPU slide finish for both tap-turns and finger-release follow-through.
            activeSlide?.let { slide ->
                Canvas(Modifier.fillMaxSize()) {
                    val offset = slideOffset.value
                    drawCachedPage(slide.outgoing, slide.outgoingLayout, style.color, backgroundColor, offset)
                    drawCachedPage(
                        slide.incoming,
                        slide.incomingLayout,
                        style.color,
                        backgroundColor,
                        offset + slide.direction * size.width,
                    )
                }
            }
        }
    }
}
