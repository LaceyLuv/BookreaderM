package org.bookreader.mobile.epub

import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.services.search.searchServiceFactory
import org.readium.r2.shared.publication.epub.EpubLayout
import org.readium.r2.shared.publication.presentation.presentation
import org.readium.r2.shared.util.*
import org.readium.r2.shared.util.asset.ContainerAsset
import org.readium.r2.shared.util.data.Container
import org.readium.r2.shared.util.data.ReadError
import org.readium.r2.shared.util.format.Format
import org.readium.r2.shared.util.format.FormatSpecification
import org.readium.r2.shared.util.format.Specification
import org.readium.r2.shared.util.mediatype.MediaType
import org.readium.r2.shared.util.resource.*
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.epub.EpubParser

/** Publication owns the virtual container; all content comes from this one validated private ZIP. */
@OptIn(ExperimentalReadiumApi::class)
object SafeEpub {
    private val HTML_EXTENSIONS = setOf("html", "xhtml", "htm")
    private val XML_EXTENSIONS = setOf("xml", "opf", "ncx", "svg")
    private val FORBIDDEN_EXTENSIONS = setOf("js", "mjs", "wasm", "epub", "zip", "cbz")
    private const val IN_MEMORY_PROTECTED_BUDGET = 8 * 1024 * 1024

    suspend fun open(
        file: File,
        readerFont: (String) -> File? = { null },
        cacheDirectory: File? = null,
        sourceSha256: String? = null,
    ): Publication {
        // withContext has prompt cancellation on return: retain ownership until delivery.
        var produced: Publication? = null
        try { return withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val deadline = System.nanoTime() + 60_000_000_000L
        fun checkpoint() { context.ensureActive(); require(System.nanoTime() < deadline) { "Publication validation time limit" } }
        val archive = BoundedZip(file, checkCancellation = ::checkpoint)
        val budget = EpubResourceBudget(archive)
        require(archive.read("mimetype", 128).toString(Charsets.US_ASCII) == "application/epub+zip") { "EPUB mimetype required" }
        require("META-INF/encryption.xml" !in archive.entries && "META-INF/rights.xml" !in archive.entries) { "Encrypted EPUB unsupported" }
        require(archive.entries.keys.none { it.startsWith("_bookreader_fonts/") }) { "Reserved reader font path" }
        for (entry in archive.entries.values) {
            checkpoint()
            val extension = entry.key.substringAfterLast('.', "").lowercase(Locale.ROOT)
            require(extension !in FORBIDDEN_EXTENSIONS) { "Active or nested resource unsupported" }
            if (extension == "css") require(entry.size <= EpubContentPolicy.MAX_MARKUP)
        }

        val diskCache = if (cacheDirectory != null && sourceSha256 != null) {
            EpubProtectedCache(cacheDirectory, sourceSha256, archive.fingerprint())
        } else null
        var loadedCache = diskCache?.tryLoad(archive, ::checkpoint)
        val allowed: Set<String>
        val protectedSizes: Map<String, Long>
        val inMemoryProtected = HashMap<String, ByteArray>()

        if (loadedCache != null) {
            for ((key, meta) in loadedCache.entries) {
                checkpoint()
                budget.protectedMarkup(key, meta.size)
            }
            allowed = loadedCache.allowed
            protectedSizes = loadedCache.protectedSizes()
        } else {
            val sizes = HashMap<String, Long>()
            val allProtected = if (diskCache != null) LinkedHashMap<String, ByteArray>() else null
            var inMemoryBytes = 0
            for (entry in archive.entries.values) {
                checkpoint()
                val extension = entry.key.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (extension in HTML_EXTENSIONS) {
                    val bytes = archive.read(entry.key, EpubContentPolicy.MAX_MARKUP)
                    // protectXhtml invokes parseXml -> validateXml(content=true); avoid a redundant SAX pass.
                    val protected = EpubContentPolicy.protectXhtml(bytes, entry.key)
                    budget.protectedMarkup(entry.key, protected.size)
                    sizes[entry.key] = protected.size.toLong()
                    allProtected?.put(entry.key, protected)
                    if (inMemoryBytes + protected.size <= IN_MEMORY_PROTECTED_BUDGET) {
                        inMemoryProtected[entry.key] = protected
                        inMemoryBytes += protected.size
                    }
                } else if (extension in XML_EXTENSIONS) {
                    val bytes = archive.read(entry.key, EpubContentPolicy.MAX_MARKUP)
                    EpubContentPolicy.validateXml(bytes, extension == "svg", entry.key)
                }
            }
            allowed = EpubPackagePolicy.validate(archive)
            checkpoint()
            if (diskCache != null && allProtected != null) {
                loadedCache = diskCache.store(allowed, allProtected, ::checkpoint)
            }
            protectedSizes = sizes
        }

        checkpoint()
        // Share the already-validated BoundedZip entries with a fresh owner cancellation check so
        // the container never inherits the opening coroutine's Job or 60s open deadline.
        val container = PublicationContainer(archive, allowed, protectedSizes, inMemoryProtected, loadedCache, readerFont)
        var opened: Publication? = null
        try {
            val asset = ContainerAsset(Format(FormatSpecification(Specification.Epub, Specification.Zip), MediaType.EPUB, FileExtension("epub")), container)
            val publication = PublicationOpener(EpubParser()).open(asset, allowUserInteraction = false, onCreatePublication = {
                servicesBuilder.searchServiceFactory = { BoundedEpubSearchService(it.manifest, it.container) }
            })
                .getOrElse { throw IllegalArgumentException("EPUB parser rejected publication") }
            opened = publication
            check(publication.findService(org.readium.r2.shared.publication.services.search.SearchService::class) is BoundedEpubSearchService)
            budget.readingOrder(publication.readingOrder.map { requireNotNull(it.url().path) })
            if (publication.metadata.presentation.layout == EpubLayout.FIXED) {
                error("Fixed-layout EPUB unsupported")
            }
            require(publication.readingOrder.all { it.mediaType?.isHtml == true && it.url() !is AbsoluteUrl }) { "Unsupported EPUB reading order" }
            produced = publication
            publication
        } catch (failure: Throwable) {
            try { opened?.close() } finally { container.close() }
            throw failure
        }
        } } catch (failure: Throwable) {
            produced?.close()
            throw failure
        }
    }
}

/** Exposes pre-validated exact byte length so Readium's positions service avoids reading every chapter. */
private class KnownLengthResource(
    private val knownLength: Long,
    private val delegate: InMemoryResource,
) : Resource by delegate {
    override suspend fun length(): Try<Long, ReadError> = Try.success(knownLength)
}

private class PublicationContainer(
    validatedArchive: BoundedZip,
    private val allowed: Set<String>,
    private val protectedSizes: Map<String, Long>,
    private val inMemoryProtected: MutableMap<String, ByteArray>,
    private val diskCache: EpubProtectedCache.Loaded?,
    private val readerFont: (String) -> File?,
) : Container<Resource> {
    private val closed = AtomicBoolean(false)
    private val archive = validatedArchive.withCancellation { check(!closed.get()) { "Publication closed" } }
    override val entries: Set<Url> = archive.entries.keys.filter { it in allowed }.map { requireNotNull(Url.fromDecodedPath(it)) }.toSet()
    override fun get(url: Url): Resource? {
        if (closed.get() || url is AbsoluteUrl || java.net.URI(url.toString()).rawQuery != null) return null
        val key = url.path ?: return null
        Regex("_bookreader_fonts/([0-9a-f]{64})\\.ttf").matchEntire(key)?.let { match ->
            val id = match.groupValues[1]
            val font = readerFont(id) ?: return null
            return InMemoryResource(null, Resource.Properties()) {
                withContext(Dispatchers.IO) {
                    try {
                        currentCoroutineContext().ensureActive()
                        require(font.length() in 12..20L * 1024 * 1024)
                        val bytes = font.inputStream().use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                require(output.size() + count <= 20 * 1024 * 1024)
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray()
                        }
                        require(bytes.size <= 20 * 1024 * 1024)
                        require(java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } == id)
                        currentCoroutineContext().ensureActive()
                        Try.success(bytes)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { Try.failure(ReadError.Decoding(failure)) }
                }
            }
        }
        if (key !in allowed) return null
        val entry = archive.entries[key] ?: return null
        val extension = key.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isHtml = extension in setOf("html", "xhtml", "htm")
        val knownLength = if (isHtml) protectedSizes[key] ?: entry.size else entry.size
        val delegate = InMemoryResource(null, Resource.Properties()) {
            withContext(Dispatchers.IO) {
                try {
                    val context = currentCoroutineContext()
                    context.ensureActive()
                    check(!closed.get()) { "Publication closed" }
                    if (isHtml) {
                        val cachedMemory = synchronized(inMemoryProtected) { inMemoryProtected[key] }
                        if (cachedMemory != null) return@withContext Try.success(cachedMemory)
                        if (diskCache != null) {
                            return@withContext Try.success(diskCache.readVerified(key, context::ensureActive))
                        }
                    }
                    val limit = if (extension in setOf("xml", "opf", "ncx", "html", "xhtml", "htm", "svg", "css")) EpubContentPolicy.MAX_MARKUP else 64 * 1024 * 1024
                    val bytes = archive.read(entry.key, limit, context::ensureActive)
                    Try.success(if (isHtml) EpubContentPolicy.protectXhtml(bytes, key) else bytes)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { Try.failure(ReadError.Decoding(failure)) }
            }
        }
        return KnownLengthResource(knownLength, delegate)
    }
    override fun close() {
        closed.set(true)
        synchronized(inMemoryProtected) { inMemoryProtected.clear() }
    }
}
