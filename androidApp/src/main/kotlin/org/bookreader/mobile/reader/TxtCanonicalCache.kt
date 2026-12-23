package org.bookreader.mobile.reader

import android.annotation.SuppressLint
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.text.BreakIterator
import java.util.Locale
import java.util.UUID
import org.bookreader.mobile.encoding.TxtDecoder
import org.bookreader.mobile.encoding.TxtDecodeFailure
import org.bookreader.mobile.encoding.TxtDecodingException
import org.bookreader.mobile.encoding.TxtEncoding
import org.bookreader.mobile.model.Book
import org.bookreader.mobile.model.BookAvailability

class TxtSourceException(val availability: BookAvailability) : java.io.IOException("Managed TXT unavailable")

data class TxtFragment(val start: Long, val length: Int)
data class TxtCacheSnapshot(
    val fragments: List<TxtFragment> = emptyList(),
    val committedLength: Long = 0,
    val complete: Boolean = false,
    val knownLength: Boolean = complete,
)

/** Derived cache only. The private original and database are never modified here. */
class TxtCanonicalCache internal constructor(
    private val book: Book,
    private val directory: File,
    private val readAt: (FileChannel, ByteBuffer, Long) -> Int,
) : Closeable {
    constructor(book: Book, directory: File) : this(book, directory, { channel, buffer, position ->
        channel.read(buffer, position)
    })

    private val revision = requireNotNull(book.currentRevision)
    private val key = MessageDigest.getInstance("SHA-256").digest(revision.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val canonical = File(directory, "$key-v$VERSION.utf16")
    private val marker = File(directory, "$key-v$VERSION.index")
    private var readable: File = canonical
    private val channelLock = Any()
    private var closed = false
    private var openChannel: ManagedChannel? = null

    // All reference changes run under channelLock. The slot owns the initial reference.
    private class ManagedChannel(val file: File) {
        val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
        private var references = 1

        fun tryAcquire(): Boolean {
            if (references == 0 || !channel.isOpen) return false
            references++
            return true
        }

        fun release() {
            check(references > 0)
            if (--references == 0) runCatching { channel.close() }
        }
    }

    private var current = TxtCacheSnapshot()
    private val textLru = object : LinkedHashMap<Int, String>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?): Boolean = size > 8
    }
    private var rangeWindowStart = 0L
    private var rangeWindowText = ""

    @Synchronized fun snapshot(): TxtCacheSnapshot = current

    override fun close() = synchronized(channelLock) {
        closed = true
        detachChannel()
    }

    private fun ensureOpen() = synchronized(channelLock) {
        if (closed) throw ClosedChannelException()
    }

    private fun closeChannel() = synchronized(channelLock) { detachChannel() }

    private fun detachChannel() {
        val old = openChannel
        openChannel = null
        old?.release()
    }

    // Acquire while holding the snapshot monitor so rename cannot invalidate the path.
    private fun acquireChannel(): ManagedChannel = synchronized(channelLock) {
        if (closed) throw ClosedChannelException()
        val cached = openChannel
        if (cached != null && cached.file == readable && cached.tryAcquire()) return@synchronized cached
        detachChannel()
        val fresh = ManagedChannel(readable)
        check(fresh.tryAcquire())
        openChannel = fresh
        fresh
    }

    private fun readUtf16Bytes(lease: ManagedChannel, byteOffset: Long, byteLength: Int): ByteArray {
        try {
            val bytes = ByteArray(byteLength)
            val buffer = ByteBuffer.wrap(bytes)
            var position = byteOffset
            while (buffer.hasRemaining()) {
                val read = readAt(lease.channel, buffer, position)
                if (read < 0) throw java.io.EOFException("Unexpected EOF in canonical cache")
                position += read
            }
            return bytes
        } finally {
            synchronized(channelLock) { lease.release() }
        }
    }

    private fun decodeUtf16Le(bytes: ByteArray, charCount: Int): CharArray =
        CharArray(charCount) { i ->
            ((bytes[i * 2].toInt() and 255) or ((bytes[i * 2 + 1].toInt() and 255) shl 8)).toChar()
        }

    /** A percentage seek lands on the same bounded grapheme boundaries as the canonical fragments. */
    @Synchronized fun anchorAtOrBefore(offset: Long): Long {
        ensureOpen()
        require(current.complete && offset in 0..current.committedLength)
        if (offset == current.committedLength) return offset
        val index = fragmentFor(offset)
        val fragment = current.fragments[index]
        val relative = (offset - fragment.start).toInt()
        val text = readFragment(index)
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
        return fragment.start + if (iterator.isBoundary(relative)) relative else iterator.preceding(relative).coerceAtLeast(0)
    }

    /** Bounded canonical window; a cache fragment never inserts a paragraph boundary. */
    @Synchronized fun readRange(start: Long, maxUnits: Int): String {
        ensureOpen()
        require(maxUnits in 1..65_536 && start in 0..current.committedLength)
        val count = minOf(maxUnits.toLong(), current.committedLength - start).toInt()
        if (count == 0) return ""
        val canBuffer = current.complete || current.knownLength
        if (canBuffer && rangeWindowText.isNotEmpty() &&
            start >= rangeWindowStart && start + count <= rangeWindowStart + rangeWindowText.length
        ) {
            val local = (start - rangeWindowStart).toInt()
            val slice = rangeWindowText.substring(local, local + count)
            require(!slice.first().isLowSurrogate()) { "Invalid canonical boundary" }
            return if (slice.last().isHighSurrogate()) slice.substring(0, slice.length - 1) else slice
        }
        val fetch = if (canBuffer) {
            minOf(maxOf(count, 32_768).toLong(), current.committedLength - start).toInt()
        } else {
            count
        }
        val bytes = readUtf16Bytes(acquireChannel(), start * 2, fetch * 2)
        val chars = decodeUtf16Le(bytes, fetch)
        require(chars.isEmpty() || !chars.first().isLowSurrogate()) { "Invalid canonical boundary" }
        val loaded = String(chars)
        if (canBuffer) {
            rangeWindowStart = start
            rangeWindowText = loaded
        }
        val end = if (chars[count - 1].isHighSurrogate()) count - 1 else count
        return loaded.substring(0, end)
    }

    /**
     * Independent positional read for background indexing so sequential counting never contends
     * with the foreground page reader's synchronized rolling window.
     */
    fun readRangeIndependent(start: Long, maxUnits: Int): String {
        val count: Int
        val lease = synchronized(this) {
            ensureOpen()
            require(maxUnits in 1..65_536 && start in 0..current.committedLength)
            count = minOf(maxUnits.toLong(), current.committedLength - start).toInt()
            if (count == 0) return ""
            acquireChannel()
        }
        val bytes = readUtf16Bytes(lease, start * 2, count * 2)
        val chars = decodeUtf16Le(bytes, count)
        require(chars.isEmpty() || !chars.first().isLowSurrogate()) { "Invalid canonical boundary" }
        val end = if (chars[count - 1].isHighSurrogate()) count - 1 else count
        return String(chars, 0, end)
    }

    @Synchronized fun readFragment(index: Int): String {
        ensureOpen()
        textLru[index]?.let { return it }
        val fragment = current.fragments[index]
        val bytes = readUtf16Bytes(acquireChannel(), fragment.start * 2, fragment.length * 2)
        val chars = decodeUtf16Le(bytes, fragment.length)
        return String(chars).also { textLru[index] = it }
    }

    @Synchronized fun fragmentFor(offset: Long): Int {
        val fragments = current.fragments
        require(fragments.isNotEmpty())
        require(offset in 0..current.committedLength)
        var low = 0
        var high = fragments.lastIndex
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (fragments[middle].start <= offset) low = middle else high = middle - 1
        }
        return low
    }

    fun openOrBuild(original: File, checkCancellation: () -> Unit, publish: (TxtCacheSnapshot) -> Unit) {
        ensureOpen()
        require(book.normalizationVersion == 1) { "Unsupported normalization version" }
        if (!original.isFile) throw TxtSourceException(BookAvailability.MISSING)
        if (original.length() != book.sourceByteSize) throw TxtSourceException(BookAvailability.CORRUPT)
        directory.mkdirs()
        if (loadCompleted()) {
            publish(snapshot()) // Show the bounded prefix/target page while integrity is checked in the background.
            try { checkDigest(original, book.sourceSha256, checkCancellation, book.sourceByteSize) }
            catch (invalid: IllegalArgumentException) {
                closeChannel()
                throw TxtSourceException(BookAvailability.CORRUPT)
            }
            val expectedCanonical = DataInputStream(marker.inputStream().buffered()).use { input ->
                input.readInt(); input.readUTF(); input.readUTF()
            }
            try { checkDigest(canonical, expectedCanonical, checkCancellation) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                closeChannel()
                marker.delete()
                canonical.delete()
                throw failure
            }
            synchronized(this) { current = current.copy(complete = true, knownLength = true) }
            publish(snapshot())
            return
        }
        closeChannel()
        directory.listFiles()?.filter { it.name.startsWith("$key-") && it.name.endsWith("building") }
            ?.forEach { it.delete() }
        require(currentlyFreeBytes(directory) >= book.sourceByteSize * 2 + 64 * 1024) { "Insufficient canonical cache space" }
        val temporary = File(directory, "$key-${UUID.randomUUID()}.building")
        val indexTemporary = File(directory, "$key-${UUID.randomUUID()}.index-building")
        val fragments = ArrayList<TxtFragment>()
        var offset = 0L
        val pending = StringBuilder(MAX_FRAGMENT * 2)
        val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT)
        val canonicalDigest = MessageDigest.getInstance("SHA-256")
        var lastPublishNanos = 0L
        try {
            RandomAccessFile(temporary, "rw").use { output ->
                synchronized(this) {
                    readable = temporary
                    current = TxtCacheSnapshot()
                    textLru.clear()
                    rangeWindowStart = 0L
                    rangeWindowText = ""
                }
                fun findSafeSplit(): Int {
                    val prev = pending[MAX_FRAGMENT - 1]
                    val next = pending[MAX_FRAGMENT]
                    // Fast UAX #29 path: LF always breaks (GB4) and two ASCII printables never join.
                    if (prev == '\n' || (prev in ' '..'~' && next in ' '..'~')) return MAX_FRAGMENT
                    val windowStart = (MAX_FRAGMENT - 256).coerceAtLeast(0)
                    val windowEnd = minOf(pending.length, MAX_FRAGMENT + 64)
                    boundaries.setText(pending.substring(windowStart, windowEnd))
                    val relativeSplit = boundaries.preceding((MAX_FRAGMENT - windowStart) + 1)
                    if (relativeSplit > 0) return windowStart + relativeSplit
                    boundaries.setText(pending.toString())
                    return boundaries.preceding(MAX_FRAGMENT + 1)
                }
                fun commit(length: Int, forcePublish: Boolean = false) {
                    checkCancellation()
                    val bytes = ByteArray(length * 2)
                    for (index in 0 until length) {
                        val code = pending[index].code
                        bytes[index * 2] = code.toByte()
                        bytes[index * 2 + 1] = (code ushr 8).toByte()
                    }
                    output.write(bytes)
                    canonicalDigest.update(bytes)
                    val fragCount = synchronized(fragments) {
                        fragments += TxtFragment(offset, length)
                        fragments.size
                    }
                    offset += length
                    pending.delete(0, length)
                    val next = TxtCacheSnapshot(fragmentView(fragments), offset, complete = false, knownLength = false)
                    synchronized(this) { current = next }
                    val now = System.nanoTime()
                    if (forcePublish || fragCount == 1 || now - lastPublishNanos >= PUBLISH_INTERVAL_NANOS) {
                        lastPublishNanos = now
                        publish(next)
                    }
                }
                val digest = MessageDigest.getInstance("SHA-256")
                try {
                    DigestInputStream(original.inputStream().buffered(128 * 1024), digest).use { input ->
                        TxtDecoder.decode(input, requireNotNull(TxtEncoding.fromId(requireNotNull(book.encodingId))),
                            cancellationCheck = checkCancellation) { chunk ->
                            pending.append(chunk)
                            while (pending.length > MAX_FRAGMENT) {
                                val split = findSafeSplit()
                                require(split > 0) { "Text cluster exceeds fragment limit" }
                                commit(split)
                            }
                        }
                    }
                } catch (failure: TxtDecodingException) {
                    if (failure.code in setOf(TxtDecodeFailure.MALFORMED_INPUT,
                            TxtDecodeFailure.BOM_MISMATCH, TxtDecodeFailure.BINARY_CONTENT)) {
                        // Strict decoding can fail before EOF. Verify the original before calling
                        // it corrupt; a decoder/platform regression must not change availability.
                        try { checkDigest(original, book.sourceSha256, checkCancellation, book.sourceByteSize) }
                        catch (invalid: IllegalArgumentException) { throw TxtSourceException(BookAvailability.CORRUPT) }
                    }
                    throw failure
                }
                if (digest.digest().joinToString("") { "%02x".format(it) } != book.sourceSha256)
                    throw TxtSourceException(BookAvailability.CORRUPT)
                if (pending.isNotEmpty()) commit(pending.length, forcePublish = true)
                require(fragments.isNotEmpty()) { "EMPTY_TXT" }
                output.fd.sync()
            }
            checkCancellation()
            DataOutputStream(indexTemporary.outputStream().buffered()).use { index ->
                index.writeInt(VERSION)
                index.writeUTF(revision)
                index.writeUTF(canonicalDigest.digest().joinToString("") { "%02x".format(it) })
                index.writeLong(offset)
                index.writeInt(fragments.size)
                fragments.forEach { index.writeLong(it.start); index.writeInt(it.length) }
            }
            synchronized(this) {
                // Retire the temporary slot. Existing reads keep their handle across rename.
                closeChannel()
                // The completion index is published last; partial files never count as READY.
                check(temporary.renameTo(canonical)) { "Cannot publish canonical cache" }
                check(indexTemporary.renameTo(marker)) { "Cannot publish canonical index" }
                readable = canonical
                current = TxtCacheSnapshot(fragmentView(fragments), offset, complete = true, knownLength = true)
            }
            publish(snapshot())
        } finally {
            if (readable === temporary) closeChannel()
            temporary.delete()
            indexTemporary.delete()
        }
    }

    private fun loadCompleted(): Boolean = synchronized(this) {
        if (!canonical.isFile || !marker.isFile) return false
        try {
            DataInputStream(marker.inputStream().buffered()).use { input ->
                require(input.readInt() == VERSION && input.readUTF() == revision)
                require(input.readUTF().matches(Regex("[a-f0-9]{64}")))
                val total = input.readLong()
                val count = input.readInt()
                require(total > 0 && total <= book.sourceByteSize * 2 && count in 1..100_000)
                require(canonical.length() == total * 2)
                var expected = 0L
                val fragments = List(count) {
                    val start = input.readLong()
                    val length = input.readInt()
                    require(start == expected && length in 1..MAX_FRAGMENT)
                    expected += length
                    TxtFragment(start, length)
                }
                require(expected == total && input.read() == -1)
                closeChannel()
                readable = canonical
                current = TxtCacheSnapshot(fragments, total, complete = false, knownLength = true)
                true
            }
        } catch (_: Exception) { false }
    }

    private fun checkDigest(file: File, expected: String, checkCancellation: () -> Unit,
        maxBytes: Long = file.length()) {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(128 * 1024)
        var total = 0L
        file.inputStream().use { input ->
            while (true) {
                checkCancellation()
                val count = input.read(bytes)
                if (count < 0) break
                total += count
                require(total <= maxBytes) { "Managed file size changed" }
                digest.update(bytes, 0, count)
            }
        }
        require(total == maxBytes && digest.digest().joinToString("") { "%02x".format(it) } == expected) {
            "Managed copy or canonical cache checksum changed"
        }
    }

    // Deliberately count current free space only, without allocation or cache reclamation.
    // StorageManager's allocatable capacity includes reclaimable caches; this preflight does
    // not reserve disk or guarantee against later OS eviction. Actual write failures still
    // close handles and remove only this build's temporary files in openOrBuild's finally.
    @SuppressLint("UsableSpace")
    private fun currentlyFreeBytes(directory: File): Long = directory.usableSpace

    /** Fixed-size view over append-only metadata: no per-fragment full-index copies or queued jobs. */
    private fun fragmentView(fragments: ArrayList<TxtFragment>): List<TxtFragment> {
        val count = synchronized(fragments) { fragments.size }
        return object : AbstractList<TxtFragment>() {
            override val size = count
            override fun get(index: Int): TxtFragment {
                require(index in 0 until count)
                return synchronized(fragments) { fragments[index] }
            }
        }
    }

    companion object {
        const val MAX_FRAGMENT = 16 * 1024
        const val VERSION = 2
        private const val PUBLISH_INTERVAL_NANOS = 60_000_000L
    }
}
