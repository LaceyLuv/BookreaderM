package org.bookreader.mobile.comic

import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bookreader.mobile.epub.ArchiveBookmarkAccess
import org.bookreader.mobile.epub.ArchiveBookmarkController
import org.bookreader.mobile.locator.ComicLocator
import org.bookreader.mobile.locator.ComicLocatorPayload
import org.bookreader.mobile.model.Book
import org.bookreader.mobile.reader.*
import org.bookreader.mobile.repository.*
import org.bookreader.mobile.settings.*

internal suspend fun ArchiveBookmarkAccess.addBookmark(
    session: ProgressSession, locator: ComicLocator, manifest: ComicManifest, fallbackIndex: Int,
): BookmarkWriteResult {
    val index = manifest.indexOf(locator.payload.entryKey).takeIf { it >= 0 } ?: fallbackIndex
    val label = formatComicBookmarkLabel(index, manifest.entryKeys.size)
    return add(java.util.UUID.randomUUID().toString(), session, locator, label, System.currentTimeMillis())
}

data class ComicReaderUi(val manifest: ComicManifest? = null, val index: Int = 0,
    val fatalError: Boolean = false,
    val sourceAvailability: org.bookreader.mobile.model.BookAvailability? = null,
    val settings: ReaderSettings = ReaderSettings(),
    val settingsError: Boolean = false, val settingsSaving: Boolean = false, val hostVersion: Int = 0,
    val bookmarks: List<Bookmark> = emptyList(), val bookmarkCursor: BookmarkCursor? = null,
    val bookmarkError: Boolean = false, val canReturn: Boolean = false)

/** Owns one verified archive and writer. Composed pages own and release their bitmap leases. */
class ComicReaderController(val book: Book, private val file: File, private val cacheDirectory: File,
    verifySource: suspend () -> Unit, access: ReaderProgressAccess, parent: CoroutineScope,
    private val settingsAccess: ReaderSettingsAccess, private val bookmarks: ArchiveBookmarkAccess) {
    private data class PrefetchKey(val entry: String, val width: Int, val height: Int)

    private val lifetime = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + lifetime)
    val progress = ArchiveProgressController(book, access, scope)
    private val mutableState = MutableStateFlow(ComicReaderUi())
    val state = mutableState.asStateFlow()
    private val bookmarkController = ArchiveBookmarkController(book, bookmarks, scope,
        onPage = { page, cursor ->
            mutableState.update { it.copy(bookmarks = page, bookmarkCursor = cursor, bookmarkError = false) }
        },
        onError = { mutableState.update { it.copy(bookmarkError = true) } },
    )
    private val decoder = AtomicReference<ComicImageDecoder?>(null)
    private val prefetchCache = LinkedHashMap<PrefetchKey, ComicImage>()
    @Volatile private var lastViewport: Pair<Int, Int>? = null
    private var prefetchJob: Job? = null
    private val closeMutex = Mutex()
    private var closing = false
    private var pendingJump = false
    private var requestedAnchor: ComicLocatorPayload? = null
    private var returnAnchor: ComicLocatorPayload? = null
    var loadedSettings: LoadedReaderSettings? = null
        private set
    private var settingsJob: Job? = null
    init {
        lifetime.invokeOnCompletion {
            clearPrefetchCache()
            decoder.getAndSet(null)?.close()
        }
    }
    private val opening = scope.launch {
        val settingsDeferred = async {
            try { settingsAccess.load(book.id) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ReaderSettingsRead.Error }
        }
        val verifyDeferred = async {
            try { verifySource(); null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { failure }
        }
        try {
            val loaded = progress.state.first { it.phase != ArchiveReaderPhase.LOADING_PROGRESS }
            check(loaded.phase == ArchiveReaderPhase.RESTORING)
            when (val settings = settingsDeferred.await()) {
                is ReaderSettingsRead.Ready -> { loadedSettings = settings.value; mutableState.update { it.copy(settings = settings.value.effective) } }
                ReaderSettingsRead.Error -> mutableState.update { it.copy(settingsError = true) }
            }
            verifyDeferred.await()?.let { throw it }
            val inspected = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                val result = ComicManifest.inspectWithArchive(file, book.sourceSha256, context::ensureActive)
                check(cacheDirectory.mkdirs() || cacheDirectory.isDirectory)
                // Derived manifest only: rebuild from the verified source on every open.
                // Opaque source hash binds the stable sort version; never use archive names as paths.
                val destination = File(cacheDirectory, "${book.sourceSha256}-sort-1.json")
                val temporary = File.createTempFile("manifest-", ".tmp", cacheDirectory)
                try {
                    val json = org.json.JSONObject().put("sourceSha256", result.manifest.sourceSha256).put("sortVersion", 1)
                        .put("entryKeys", org.json.JSONArray(result.manifest.entryKeys))
                    temporary.writeText(json.toString())
                    context.ensureActive()
                    check(temporary.renameTo(destination))
                } finally { temporary.delete() }
                result
            }
            val manifest = inspected.manifest
            val original = loaded.original as? ComicLocator
            val index = original?.let { manifest.indexOf(it.payload.entryKey).also { value -> require(value >= 0) } } ?: 0
            decoder.set(ComicImageDecoder(file, File(cacheDirectory, "decode-${book.id}"), existingArchive = inspected.archive))
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(manifest = manifest, index = index) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            progress.restorationFailed()
            mutableState.update { it.copy(fatalError = true, sourceAvailability = (failure as? ArchiveSourceException)?.availability) }
        }
        finally {
            settingsDeferred.cancel()
            verifyDeferred.cancel()
        }
    }
    suspend fun decode(entry: String, width: Int, height: Int): ComicImage {
        check(!closing && state.value.manifest?.indexOf(entry)?.let { it >= 0 } == true)
        lastViewport = width to height
        val cached = synchronized(prefetchCache) {
            prefetchCache.remove(PrefetchKey(entry, width, height))
        }
        if (cached != null) return cached
        prefetchJob?.cancel()
        val activeDecoder = requireNotNull(decoder.get())
        // Ensure foreground decode always has full budget and never contends with stale prefetches.
        if (activeDecoder.retainedBitmapBytes > activeDecoder.bitmapBudget / 4) {
            clearPrefetchCache()
        } else {
            evictMismatchedPrefetch(width, height)
        }
        return activeDecoder.decode(entry, width, height)
    }
    fun anchor(): ComicLocatorPayload? = requestedAnchor ?: (progress.state.value.accepted as? ComicLocator)?.payload
    fun renderReady(entry: String, generation: Int) {
        if (closing || state.value.manifest?.entryKeys?.getOrNull(state.value.index) != entry) return
        progress.restored(generation)
        if (pendingJump) scope.launch {
            val ready = progress.state.first { it.phase !in setOf(ArchiveReaderPhase.RESTORING, ArchiveReaderPhase.REFLOWING) }
            if (ready.phase == ArchiveReaderPhase.READY && state.value.manifest?.entryKeys?.getOrNull(state.value.index) == entry) {
                val target = requestedAnchor
                pendingJump = false; requestedAnchor = null
                visible(entry, target?.normalizedX ?: .5, target?.normalizedY ?: 0.0, true)
            }
        }
        if (state.value.settings.readingMode == TxtReadingMode.PAGES) {
            schedulePrefetch()
        }
    }
    private fun schedulePrefetch() {
        if (closing) return
        val manifest = state.value.manifest ?: return
        val viewport = lastViewport ?: return
        val activeDecoder = decoder.get() ?: return
        val currentIndex = state.value.index
        val targets = listOfNotNull(
            manifest.entryKeys.getOrNull(currentIndex + 1),
            manifest.entryKeys.getOrNull(currentIndex - 1),
        )
        val keepKeys = targets.map { PrefetchKey(it, viewport.first, viewport.second) }.toSet()
        val victims = mutableListOf<ComicImage>()
        synchronized(prefetchCache) {
            val iterator = prefetchCache.entries.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.key !in keepKeys) {
                    iterator.remove()
                    victims += item.value
                }
            }
        }
        victims.forEach { it.close() }
        if (targets.isEmpty()) return
        prefetchJob?.cancel()
        prefetchJob = scope.launch(Dispatchers.IO) {
            for (target in targets) {
                ensureActive()
                if (closing) return@launch
                val key = PrefetchKey(target, viewport.first, viewport.second)
                val alreadyCached = synchronized(prefetchCache) { key in prefetchCache }
                if (alreadyCached) continue
                if (activeDecoder.retainedBitmapBytes > activeDecoder.bitmapBudget / 4) break
                val decoded = try {
                    activeDecoder.decode(target, viewport.first, viewport.second)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
                val accepted = synchronized(prefetchCache) {
                    if (closing || prefetchCache.size >= 2 || key in prefetchCache ||
                        activeDecoder.retainedBitmapBytes > activeDecoder.bitmapBudget / 2) {
                        false
                    } else {
                        prefetchCache[key] = decoded
                        true
                    }
                }
                if (!accepted) decoded.close()
            }
        }
    }
    private fun evictMismatchedPrefetch(width: Int, height: Int) {
        val victims = mutableListOf<ComicImage>()
        synchronized(prefetchCache) {
            val iterator = prefetchCache.entries.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.key.width != width || item.key.height != height) {
                    iterator.remove()
                    victims += item.value
                }
            }
        }
        victims.forEach { it.close() }
    }
    private fun clearPrefetchCache() {
        val victims = synchronized(prefetchCache) {
            val list = prefetchCache.values.toList()
            prefetchCache.clear()
            list
        }
        victims.forEach { it.close() }
    }
    fun visible(entry: String, x: Double, y: Double, user: Boolean) {
        if (!user || closing || progress.state.value.phase != ArchiveReaderPhase.READY) return
        val manifest = state.value.manifest ?: return
        val index = manifest.indexOf(entry); if (index < 0) return
        val locator = ComicLocator(requireNotNull(book.currentRevision), ComicLocatorPayload(entry,
            imageIndexHint = index, normalizedX = x.coerceIn(0.0, 1.0), normalizedY = y.coerceIn(0.0, 1.0)))
        progress.userAnchor(progress.state.value.generation, locator, (index + y.coerceIn(0.0, 1.0)) / manifest.entryKeys.size * 100)
        mutableState.update { it.copy(index = index) }
    }
    fun move(delta: Int) = goIndex(state.value.index + delta)
    private fun rememberOrigin() {
        if (returnAnchor != null) return
        val key = state.value.manifest?.entryKeys?.getOrNull(state.value.index) ?: return
        returnAnchor = anchor() ?: ComicLocatorPayload(key, imageIndexHint = state.value.index, normalizedX = .5, normalizedY = 0.0)
        mutableState.update { it.copy(canReturn = true) }
    }
    fun seek(fraction: Float) {
        if (!fraction.isFinite() || progress.state.value.phase != ArchiveReaderPhase.READY) return
        val manifest = state.value.manifest ?: return
        rememberOrigin()
        goIndex((fraction.coerceIn(0f, 1f) * (manifest.entryKeys.size - 1)).toInt())
    }
    fun returnFromJump() {
        val anchor = returnAnchor ?: return
        val index = state.value.manifest?.indexOf(anchor.entryKey) ?: return
        if (index < 0 || progress.state.value.phase != ArchiveReaderPhase.READY) return
        returnAnchor = null
        mutableState.update { it.copy(canReturn = false) }
        goIndex(index, anchor)
    }
    fun goIndex(index: Int, anchor: ComicLocatorPayload? = null) {
        val manifest = state.value.manifest ?: return
        if (closing || index !in manifest.entryKeys.indices || state.value.fatalError) return
        prefetchJob?.cancel()
        requestedAnchor = anchor ?: ComicLocatorPayload(manifest.entryKeys[index], imageIndexHint = index,
            normalizedX = .5, normalizedY = 0.0)
        pendingJump = true
        progress.beginReflow()
        mutableState.update { it.copy(index = index, hostVersion = it.hostVersion + 1) }
    }
    fun reflow() {
        if (progress.state.value.phase == ArchiveReaderPhase.READY) {
            prefetchJob?.cancel()
            clearPrefetchCache()
            progress.beginReflow(); mutableState.update { it.copy(hostVersion = it.hostVersion + 1) }
        }
    }
    fun saveSettings(global: ReaderSettings, book: BookReaderPreferences) {
        val expected = loadedSettings ?: return
        if (closing || settingsJob?.isActive == true || progress.state.value.phase != ArchiveReaderPhase.READY) return
        mutableState.update { it.copy(settingsSaving = true) }
        settingsJob = scope.launch {
            try {
                check(settingsAccess.save(expected, global, book) == ReaderSettingsWrite.SAVED)
                val read = settingsAccess.load(this@ComicReaderController.book.id) as? ReaderSettingsRead.Ready ?: error("Settings unavailable")
                val previous = state.value.settings
                val next = read.value.effective
                loadedSettings = read.value
                val needsReflow = previous.readingMode != next.readingMode ||
                    previous.comicDirection != next.comicDirection ||
                    previous.comicFit != next.comicFit ||
                    previous.comicGapDp != next.comicGapDp
                if (needsReflow) {
                    prefetchJob?.cancel()
                    clearPrefetchCache()
                    progress.beginReflow()
                    mutableState.update { it.copy(settings = next, settingsError = false, hostVersion = it.hostVersion + 1) }
                } else {
                    mutableState.update { it.copy(settings = next, settingsError = false) }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableState.update { it.copy(settingsError = true) } }
            finally { mutableState.update { it.copy(settingsSaving = false) } }
        }
    }
    fun toggleFullscreen() {
        val loaded = loadedSettings ?: return
        val nextFullscreen = !loaded.global.window.fullscreen
        saveSettings(
            loaded.global.copy(window = loaded.global.window.copy(fullscreen = nextFullscreen)),
            loaded.book,
        )
    }
    fun retrySettings() { scope.launch {
        when (val read = settingsAccess.load(book.id)) {
            is ReaderSettingsRead.Ready -> { loadedSettings = read.value; reflow(); mutableState.update { it.copy(settings = read.value.effective, settingsError = false) } }
            ReaderSettingsRead.Error -> mutableState.update { it.copy(settingsError = true) }
        }
    } }
    fun loadBookmarks(more: Boolean = false) {
        if (closing) return
        val ui = state.value
        bookmarkController.load(more, ui.bookmarks, ui.bookmarkCursor)
    }

    fun addBookmark() {
        if (closing) return
        val session = progress.readySession() ?: return
        val ui = state.value
        val manifest = ui.manifest ?: return
        val locator = progress.state.value.accepted as? ComicLocator ?: manifest.entryKeys.getOrNull(ui.index)?.let {
            ComicLocator(requireNotNull(book.currentRevision), ComicLocatorPayload(it, imageIndexHint = ui.index))
        } ?: return
        bookmarkController.write { bookmarks.addBookmark(session, locator, manifest, ui.index) }
    }

    fun goBookmark(value: Bookmark) {
        val locator = value.locator as? ComicLocator
        val index = locator?.let { state.value.manifest?.indexOf(it.payload.entryKey) } ?: -1
        if (index < 0) { mutableState.update { it.copy(bookmarkError = true) }; return }
        rememberOrigin()
        goIndex(index, locator?.payload)
    }
    fun deleteBookmark(id: String) {
        if (closing) return
        bookmarkController.write { bookmarks.delete(book.id, id) }
    }
    suspend fun close() = closeMutex.withLock {
        if (closing) return@withLock
        closing = true; opening.cancel(); settingsJob?.cancel(); prefetchJob?.cancel()
        try {
            bookmarkController.close()
            opening.join(); settingsJob?.join(); prefetchJob?.join(); progress.close()
        }
        finally { clearPrefetchCache(); decoder.getAndSet(null)?.close(); lifetime.cancel() }
    }
}
