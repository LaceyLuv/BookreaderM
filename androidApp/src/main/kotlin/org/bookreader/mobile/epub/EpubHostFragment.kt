package org.bookreader.mobile.epub

import android.os.Bundle
import android.os.Build
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.html.HtmlDecorationTemplate
import org.readium.r2.navigator.html.HtmlDecorationTemplates
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.WebView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import org.bookreader.mobile.settings.ReaderSettingsGesture
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import org.bookreader.mobile.R
import org.bookreader.mobile.ui.AppViewModel
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.HyperlinkNavigator
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.navigator.preferences.ReadingProgression
import org.bookreader.mobile.reader.ArchiveReaderPhase
import org.bookreader.mobile.reader.assetPath
import org.bookreader.mobile.reader.epubFamily
import org.bookreader.mobile.settings.ReaderFont
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.util.AbsoluteUrl
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.data.ReadError

/** Default-constructible wrapper installs the stable SDK factory before child restoration. */
@OptIn(ExperimentalReadiumApi::class)
class EpubHostFragment : Fragment() {
    var onCenterTap: () -> Unit = {}
    var onSettingsGesture: () -> Unit = {}
    var settingsGesture = ReaderSettingsGesture.DOUBLE_TAP
        set(value) {
            if (field != value) cancelGestures()
            field = value
        }
    var touchExploration = false
        set(value) {
            if (value) cancelGestures()
            field = value
        }
    private var selecting = false
    private var hold: Job? = null
    private var pendingMarginCheck: Any? = null
    private var singleTap: Job? = null
    private var pendingSingleTapAction: (() -> Unit)? = null
    private var downX = 0f
    private var downY = 0f
    private var tapDownX = 0f
    private var tapDownY = 0f
    private var tapX = 0f
    private var tapY = 0f
    private var held = false

    private fun cancelHold() {
        hold?.cancel()
        hold = null
        pendingMarginCheck = null
    }

    private fun cancelGestures() {
        cancelHold()
        singleTap?.cancel()
        singleTap = null
        pendingSingleTapAction = null
    }

    private fun scheduleSingleTap(
        action: () -> Unit,
        delayMs: Long = minOf(220L, ViewConfiguration.getDoubleTapTimeout().toLong()),
    ) {
        val scope = viewLifecycleOwnerLiveData.value?.lifecycleScope ?: return
        singleTap?.cancel()
        pendingSingleTapAction = action
        singleTap = scope.launch {
            delay(delayMs)
            val pending = pendingSingleTapAction
            pendingSingleTapAction = null
            singleTap = null
            pending?.invoke()
        }
    }

    private fun activeSettingsGesture(): ReaderSettingsGesture =
        controller?.state?.value?.settings?.settingsGesture ?: settingsGesture

    private fun readyForGesture() = !touchExploration && !selecting && isResumed &&
        controller?.progress?.state?.value?.phase == ArchiveReaderPhase.READY

    // Resolve the visible page, including when Readium retains adjacent WebViews.
    private fun webPageAt(node: View, x: Int, y: Int): WebView? {
        if (!node.isShown || node.alpha == 0f) return null
        if (node is WebView) {
            val bounds = android.graphics.Rect()
            val origin = IntArray(2)
            node.getLocationOnScreen(origin)
            return node.takeIf { it.getLocalVisibleRect(bounds) && bounds.contains(x - origin[0], y - origin[1]) }
        }
        if (node is ViewGroup) {
            for (i in node.childCount - 1 downTo 0) {
                webPageAt(node.getChildAt(i), x, y)?.let { return it }
            }
        }
        return null
    }

    private fun observeTouch(root: View, event: MotionEvent) {
        val activeGesture = activeSettingsGesture()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelHold()
                held = false
                downX = event.x
                downY = event.y
                if (activeGesture == ReaderSettingsGesture.DOUBLE_TAP && singleTap?.isActive == true) {
                    val slop = ViewConfiguration.get(root.context).scaledDoubleTapSlop
                    val dx = event.x - tapDownX
                    val dy = event.y - tapDownY
                    if (dx * dx + dy * dy <= slop * slop) {
                        // Keep the first tap pending until the second tap finishes WebView click dispatch.
                        pendingSingleTapAction?.let { action ->
                            scheduleSingleTap(action, ViewConfiguration.getDoubleTapTimeout().toLong())
                        }
                    }
                }
                if (activeGesture != ReaderSettingsGesture.LONG_PRESS || !readyForGesture()) return
                val origin = IntArray(2)
                root.getLocationOnScreen(origin)
                val x = origin[0] + downX
                val y = origin[1] + downY
                val scope = viewLifecycleOwnerLiveData.value?.lifecycleScope ?: return
                hold = scope.launch {
                    delay(ViewConfiguration.getLongPressTimeout().toLong() + 60L)
                    if (!readyForGesture()) return@launch
                    val page = webPageAt(root, x.toInt(), y.toInt()) ?: return@launch
                    if (page.width <= 0 || page.height <= 0) return@launch
                    page.getLocationOnScreen(origin)
                    val u = (x - origin[0]) / page.width
                    val v = (y - origin[1]) / page.height
                    if (u !in 0f..1f || v !in 0f..1f) return@launch
                    // UP cancels only the timer. A started hit test owns a separate token.
                    val pending = Any()
                    pendingMarginCheck = pending
                    // Only geometry goes in and only a literal boolean is accepted back.
                    page.evaluateJavascript("""
                        (() => {
                          const sel = window.getSelection();
                          if (!sel || !sel.isCollapsed) return false;
                          const x = $u * innerWidth, y = $v * innerHeight;
                          const el = document.elementFromPoint(x, y);
                          if (!el || el.closest('a,img,button,input,textarea,select,video,audio,svg,iframe,[contenteditable],[role=button]')) return false;
                          const pos = document.caretRangeFromPoint(x, y);
                          if (!pos) return el === document.body || el === document.documentElement;
                          const node = pos.startContainer, offset = pos.startOffset;
                          if (node.nodeType !== Node.TEXT_NODE) return el === document.body || el === document.documentElement;
                          // A nearest caret can be far outside a glyph. Check both adjacent characters.
                          for (const i of [offset - 1, offset]) {
                            if (i < 0 || i >= node.length) continue;
                            const r = document.createRange();
                            r.setStart(node, i); r.setEnd(node, i + 1);
                            for (const b of Array.from(r.getClientRects())) {
                              if (x >= b.left - 2 && x <= b.right + 2 && y >= b.top - 2 && y <= b.bottom + 2) return false;
                            }
                          }
                          return true;
                        })()
                    """.trimIndent()) { margin ->
                        if (pendingMarginCheck !== pending) return@evaluateJavascript
                        pendingMarginCheck = null
                        if (margin == "true" && readyForGesture() && page.isAttachedToWindow &&
                            webPageAt(root, x.toInt(), y.toInt()) === page &&
                            activeSettingsGesture() == ReaderSettingsGesture.LONG_PRESS) {
                            held = true
                            onSettingsGesture()
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                val slop = ViewConfiguration.get(root.context).scaledTouchSlop
                if (event.pointerCount != 1 || dx * dx + dy * dy > slop * slop) cancelGestures()
            }
            MotionEvent.ACTION_UP -> {
                hold?.cancel()
                hold = null
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> cancelGestures()
        }
    }
    private var controller: EpubReaderController? = null
    private var navigator: EpubNavigatorFragment? = null
    private var token = 0
    private var lastRendered: Locator? = null
    private val inputListener = object : InputListener {
        override fun onTap(event: TapEvent): Boolean {
            val owner = controller ?: return false
            val host = navigator ?: return false
            if (!readyForGesture()) return false
            if (pendingMarginCheck != null) return true
            if (held) {
                held = false
                return true
            }
            val width = host.publicationView.width.coerceAtLeast(1)
            val fraction = event.point.x / width
            // Readium dispatches this only after links, selection and publication handlers.
            // Physical left/right follow the publication's reading direction, including RTL.
            fun navigate() {
                if (!readyForGesture() || navigator !== host) return
                if (fraction < .25f || fraction > .75f) {
                    val right = fraction > .75f
                    val forward = right == (host.overflow.value.readingProgression == ReadingProgression.LTR)
                    owner.next(if (forward) 1 else -1)
                } else onCenterTap()
            }
            if (activeSettingsGesture() == ReaderSettingsGesture.LONG_PRESS) {
                navigate()
                return true
            }
            val x = event.point.x.toFloat()
            val y = event.point.y.toFloat()
            val slop = ViewConfiguration.get(requireContext()).scaledDoubleTapSlop
            val near = (x - tapX) * (x - tapX) + (y - tapY) * (y - tapY) <= slop * slop
            if (singleTap?.isActive == true && near) {
                cancelGestures()
                onSettingsGesture()
            } else {
                tapX = x
                tapY = y
                tapDownX = downX
                tapDownY = downY
                scheduleSingleTap(::navigate)
            }
            return true
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        val current = ViewModelProvider(requireActivity())[AppViewModel::class.java].state.value.epubReader
        controller = current
        val publication = current?.publication
        if (current == null || publication == null) {
            // A fresh process owns no Reader. Avoid SDK constructor restoration and let Main
            // render its normal cold Library; never reconstruct navigation from a saved book id.
            childFragmentManager.fragmentFactory = EpubNavigatorFragment.createDummyFactory()
            super.onCreate(savedInstanceState)
            return
        }
        childFragmentManager.fragmentFactory = EpubNavigatorFactory(publication).createFragmentFactory(
            current.initialLocator(), initialPreferences = current.preferences(),
            configuration = EpubNavigatorFragment.Configuration(servedAssets = listOf("reader-fonts/.*"),
                // Cutouts were introduced in API 28. On Android 8, repeated inset dispatches
                // during IME input accumulate lifecycle jobs in Readium 3.1.2's padding listener.
                shouldApplyInsetsPadding = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P,
                selectionActionModeCallback = object : ActionMode.Callback {
                    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                        selecting = true
                        cancelGestures()
                        menu.add(0, 0x426d0001, 0, "형광펜 · 메모").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                        menu.add(0, android.R.id.copy, 1, "복사")
                        menu.add(0, android.R.id.selectAll, 2, "모두 선택")
                        return true
                    }
                    override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
                    override fun onDestroyActionMode(mode: ActionMode) { selecting = false }
                    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                        val live = navigator ?: return false
                        val scope = viewLifecycleOwnerLiveData.value?.lifecycleScope ?: return false
                        when (item.itemId) {
                            0x426d0001 -> current.annotations.capture { mode.finish() }
                            android.R.id.copy -> scope.launch {
                                try {
                                val raw = live.evaluateJavascript("(() => { const s=window.getSelection(); if(!s || s.isCollapsed) return null; const r=s.getRangeAt(0); const t=r.toString(); return t.length<=262144?t:null; })()")
                                val selected = raw?.let { org.json.JSONTokener(it).nextValue() as? String }
                                if (!selected.isNullOrEmpty() && navigator === live) {
                                    val clipboard = requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("선택한 문장", selected))
                                    live.clearSelection(); mode.finish()
                                }
                                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                catch (_: Exception) {
                                    if (isAdded) android.widget.Toast.makeText(requireContext(), "선택한 문장을 복사하지 못했습니다.", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                            android.R.id.selectAll -> scope.launch {
                                live.evaluateJavascript("document.execCommand('selectAll');")
                            }
                            else -> return false
                        }
                        return true
                    }
                }, decorationTemplates = HtmlDecorationTemplates.defaultTemplates().apply {
                    set(Decoration.Style.Highlight::class, HtmlDecorationTemplate(HtmlDecorationTemplate.Layout.BOXES,
                        element = { decoration ->
                            val tint = (decoration.style as Decoration.Style.Highlight).tint
                            val rgb = "${android.graphics.Color.red(tint)},${android.graphics.Color.green(tint)},${android.graphics.Color.blue(tint)}"
                            // Validated UUID only; publication text is never interpolated into HTML.
                            """<div data-bookreader-annotation="${decoration.id}" style="background-color:rgba($rgb,0.55)!important;border-radius:2px;"/>"""
                        }))
                }).apply {
                ReaderFont.entries.forEach { font -> font.assetPath?.let { path ->
                    addFontFamilyDeclaration(font.epubFamily()) { addFontFace { addSource(path, preload = font == current.state.value.settings.font) } }
                } }
                current.customFont()?.let { font ->
                    val variableRange = org.bookreader.mobile.reader.FontFilePolicy.variableWeightRange(font.file)
                    addFontFamilyDeclaration(org.readium.r2.navigator.preferences.FontFamily("USER_${font.id}")) {
                        addFontFace {
                            addSource(requireNotNull(Url("https://readium/publication/_bookreader_fonts/${font.id}.ttf")), preload = true)
                            if (variableRange != null) setFontWeight(variableRange)
                        }
                    }
                }
            },
            listener = object : EpubNavigatorFragment.Listener {
                override fun onExternalLinkActivated(url: AbsoluteUrl) {
                    cancelGestures()
                    current.externalLink(url)
                }
                override fun shouldFollowInternalLink(link: Link, context: HyperlinkNavigator.LinkContext?): Boolean {
                    cancelGestures()
                    current.beforeInternalLink(); return true
                }
                override fun onResourceLoadFailed(href: Url, error: ReadError) { current.fail("EPUB 리소스를 읽지 못했습니다. 기존 독서 기록은 유지됩니다.") }
            }, paginationListener = object : EpubNavigatorFragment.PaginationListener {
                override fun onPageChanged(pageIndex: Int, totalPages: Int, locator: Locator) {
                    lastRendered = locator
                    navigator?.let { current.pageChanged(it, token, locator) }
                }
            })
        super.onCreate(savedInstanceState)
    }
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        object : FrameLayout(requireContext()) {
            override fun dispatchApplyWindowInsets(insets: WindowInsets): WindowInsets {
                // The outer Compose reader already lays out inside system bars. On Android 8,
                // forwarding these insets also lets nested legacy pagers request them again
                // while the dialog's keyboard changes the visible area.
                return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) insets
                else super.dispatchApplyWindowInsets(insets)
            }

            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) controller?.armMovement()
                observeTouch(this, event)
                return super.dispatchTouchEvent(event)
            }
        }.apply { id = R.id.epub_product_navigator }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val owner = controller ?: return
        if (owner.publication == null) return
        val existing = childFragmentManager.findFragmentByTag("epub-navigator") as? EpubNavigatorFragment
        val fragment = existing ?: childFragmentManager.fragmentFactory.instantiate(
            requireContext().classLoader, EpubNavigatorFragment::class.java.name) as EpubNavigatorFragment
        navigator = fragment
        fragment.addInputListener(inputListener)
        token = owner.attach(fragment) {
            if (!childFragmentManager.isDestroyed) childFragmentManager.beginTransaction().remove(fragment).commitNowAllowingStateLoss()
        }
        lastRendered?.let { owner.pageChanged(fragment, token, it) }
        if (existing == null) childFragmentManager.beginTransaction().replace(R.id.epub_product_navigator, fragment, "epub-navigator").commitNow()
    }
    override fun onPause() {
        cancelGestures()
        super.onPause()
    }

    override fun onDestroyView() {
        cancelGestures()
        selecting = false
        onSettingsGesture = {}
        navigator?.let { it.removeInputListener(inputListener); controller?.detach(it) }
        onCenterTap = {}
        navigator = null
        super.onDestroyView()
    }
}
