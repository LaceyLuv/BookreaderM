package org.bookreader.mobile.epub

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** Validate bounded central/local records before inflation. Never extract names onto the filesystem. */
class BoundedZip private constructor(
    private val file: File,
    val entries: Map<String, Entry>,
    private val sourceLength: Long,
    private val checkCancellation: () -> Unit,
) {
    data class Entry(val key: String, val size: Long, val compressedSize: Long, val crc: Long,
        val method: Int, val dataOffset: Long, val legacyName: Boolean)

    private class PendingEntry(
        val key: String,
        val rawName: ByteArray,
        val flags: Int,
        val method: Int,
        val crc: Long,
        val compressed: Long,
        val size: Long,
        val localOffset: Long,
        val directory: Boolean,
        val legacyName: Boolean,
    )

    private class ParsedArchive(val entries: Map<String, Entry>, val sourceLength: Long)

    private constructor(file: File, parsed: ParsedArchive, checkCancellation: () -> Unit) :
        this(file, parsed.entries, parsed.sourceLength, checkCancellation)

    constructor(
        file: File,
        maxSourceBytes: Long = 512L * 1024 * 1024,
        checkCancellation: () -> Unit = {},
    ) : this(file, parseArchive(file, maxSourceBytes, checkCancellation), checkCancellation)

    /** Share this validated archive directory with a new owner/cancellation check in O(1). */
    fun withCancellation(newCheckCancellation: () -> Unit): BoundedZip =
        BoundedZip(file, entries, sourceLength, newCheckCancellation)

    /** Deterministic SHA-256 fingerprint of the validated archive directory for derived caches. */
    fun fingerprint(): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val meta = "$sourceLength|${entries.size}\n".toByteArray(Charsets.UTF_8)
        digest.update(meta)
        for (entry in entries.values.sortedBy { it.key }) {
            val line = "${entry.key}|${entry.size}|${entry.compressedSize}|${entry.crc}|${entry.method}|${entry.dataOffset}\n"
            digest.update(line.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun read(key: String, maxBytes: Int, cancellationCheck: () -> Unit = {}): ByteArray {
        val entry = requireNotNull(entries[key]) { "Missing archive entry" }
        val output = ByteArrayOutputStream(minOf(entry.size, 64 * 1024).toInt())
        copyTo(key, output, maxBytes, cancellationCheck)
        return output.toByteArray()
    }

    /** The caller owns the sink and must discard it if validation or cancellation fails. */
    fun copyTo(key: String, output: OutputStream, maxBytes: Int, cancellationCheck: () -> Unit = {}): Long {
        val entry = requireNotNull(entries[key]) { "Missing archive entry" }
        require(maxBytes in 1..64 * 1024 * 1024 && entry.size <= maxBytes && file.length() == sourceLength) { "Resource read limit" }
        val start = System.nanoTime()
        return RandomAccessFile(file, "r").use { input ->
            input.seek(entry.dataOffset)
            var remaining = entry.compressedSize
            val compressed = object : InputStream() {
                override fun read(): Int = if (remaining == 0L) -1 else input.read().also { if (it >= 0) remaining-- }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (remaining == 0L) return -1
                    return input.read(bytes, offset, minOf(length.toLong(), remaining).toInt()).also { if (it > 0) remaining -= it }
                }
            }
            val inflater = if (entry.method == 8) Inflater(true) else null
            try {
                val stream = inflater?.let { InflaterInputStream(compressed, it, 16 * 1024) } ?: compressed
                var written = 0L
                val crc = CRC32(); val buffer = ByteArray(16 * 1024)
                while (true) {
                    checkCancellation(); cancellationCheck()
                    require(System.nanoTime() - start < 30_000_000_000L) { "Resource time limit" }
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(written + count <= minOf(maxBytes.toLong(), entry.size)) { "Actual resource size limit" }
                    output.write(buffer, 0, count); crc.update(buffer, 0, count); written += count
                }
                require(written == entry.size && crc.value == entry.crc) { "Resource size or CRC mismatch" }
                if (inflater != null) require(inflater.finished() && inflater.bytesRead == entry.compressedSize) { "Invalid compressed stream" }
                written
            } finally { inflater?.end() }
        }
    }

    companion object {
        private const val BUFFERED_CD_LIMIT = 16 * 1024 * 1024

        private fun parseArchive(file: File, maxSourceBytes: Long, checkCancellation: () -> Unit): ParsedArchive {
            val sourceLength = file.length()
            require(sourceLength in 22..maxSourceBytes) { "Archive source limit" }
            val entries = RandomAccessFile(file, "r").use { input ->
                val tailSize = minOf(sourceLength, 65_557).toInt()
                val tail = ByteArray(tailSize)
                input.seek(sourceLength - tailSize); input.readFully(tail)
                val eocd = (tail.size - 22 downTo 0).firstOrNull {
                    u32(tail, it) == 0x06054b50L && it + 22 + u16(tail, it + 20) == tail.size
                } ?: error("Missing archive directory")
                require(u16(tail, eocd + 4) == 0 && u16(tail, eocd + 6) == 0) { "Split archive unsupported" }
                val count = u16(tail, eocd + 10)
                require(count in 1..20_000 && u16(tail, eocd + 8) == count) { "Entry count limit" }
                val directorySize = u32(tail, eocd + 12)
                val directoryOffset = u32(tail, eocd + 16)
                require(directorySize <= 64L * 1024 * 1024 && directoryOffset + directorySize == sourceLength - tailSize + eocd) { "Directory bounds" }

                // Pass 1: Read the entire Central Directory sequentially (no back-and-forth seeks).
                val cdBytes = if (directorySize <= BUFFERED_CD_LIMIT) {
                    ByteArray(directorySize.toInt()).also {
                        input.seek(directoryOffset)
                        input.readFully(it)
                    }
                } else null
                val paths = mutableSetOf<String>()
                val pending = ArrayList<PendingEntry>(count)
                var cursor = directoryOffset
                var total = 0L
                val headerBuf = ByteArray(46)
                repeat(count) {
                    checkCancellation()
                    require(cursor + 46 <= directoryOffset + directorySize)
                    val header: ByteArray
                    val hOff: Int
                    if (cdBytes != null) {
                        header = cdBytes
                        hOff = (cursor - directoryOffset).toInt()
                    } else {
                        input.seek(cursor)
                        input.readFully(headerBuf)
                        header = headerBuf
                        hOff = 0
                    }
                    require(u32(header, hOff + 0) == 0x02014b50L) { "Invalid directory record" }
                    val flags = u16(header, hOff + 8)
                    require(flags and (1 or 64 or 8192) == 0) { "Encrypted archive unsupported" }
                    val method = u16(header, hOff + 10)
                    require(method == 0 || method == 8) { "Compression unsupported" }
                    val crc = u32(header, hOff + 16)
                    val compressed = u32(header, hOff + 20); val size = u32(header, hOff + 24)
                    val nameSize = u16(header, hOff + 28); val extraSize = u16(header, hOff + 30); val commentSize = u16(header, hOff + 32)
                    val localOffset = u32(header, hOff + 42)
                    require(compressed != 0xffffffffL && size != 0xffffffffL && localOffset != 0xffffffffL && u16(header, hOff + 34) == 0) { "ZIP64 or split archive unsupported" }
                    require(nameSize in 1..4096 && size <= 64L * 1024 * 1024) { "Resource limit" }
                    val nextCursor = cursor + 46L + nameSize + extraSize + commentSize
                    require(nextCursor <= directoryOffset + directorySize)
                    val rawName = if (cdBytes != null) {
                        cdBytes.copyOfRange(hOff + 46, hOff + 46 + nameSize)
                    } else {
                        ByteArray(nameSize).also { input.readFully(it) }
                    }
                    cursor = nextCursor
                    val utf8 = flags and 2048 != 0
                    val name = (if (utf8) Charsets.UTF_8 else if (rawName.all { it >= 0 }) Charsets.US_ASCII else charset("CP437")).newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(rawName)).toString()
                    val directory = name.endsWith('/')
                    val key = validateKey(name.removeSuffix("/"))
                    require(paths.add(Normalizer.normalize(key, Normalizer.Form.NFC))) { "Duplicate archive path" }
                    val unixType = (u32(header, hOff + 38) ushr 16).toInt() and 0xf000
                    require(unixType == 0 || unixType == 0x8000 || directory && unixType == 0x4000) { "Special file unsupported" }
                    require(localOffset + 30 <= directoryOffset)
                    total += size
                    require(total <= 4L * 1024 * 1024 * 1024) { "Logical archive size limit" }
                    if (directory) require(size == 0L)
                    pending += PendingEntry(key, rawName, flags, method, crc, compressed, size, localOffset, directory, !utf8 && rawName.any { it < 0 })
                }
                require(cursor == directoryOffset + directorySize)

                // Pass 2: Validate Local File Headers in ascending offset order for sequential disk reads.
                val order = pending.indices.sortedBy { pending[it].localOffset }
                val dataOffsets = LongArray(pending.size)
                val intervals = ArrayList<Pair<Long, Long>>(pending.size)
                val localBuf = ByteArray(30)
                for (idx in order) {
                    checkCancellation()
                    val item = pending[idx]
                    input.seek(item.localOffset)
                    input.readFully(localBuf)
                    val nameSize = item.rawName.size
                    require(u32(localBuf, 0) == 0x04034b50L && u16(localBuf, 6) == item.flags && u16(localBuf, 8) == item.method && u16(localBuf, 26) == nameSize) { "Local header mismatch" }
                    val localName = ByteArray(nameSize); input.readFully(localName)
                    require(item.rawName.contentEquals(localName)) { "Local name mismatch" }
                    if (item.flags and 8 == 0) require(u32(localBuf, 14) == item.crc && u32(localBuf, 18) == item.compressed && u32(localBuf, 22) == item.size) { "Local size mismatch" }
                    val dataOffset = item.localOffset + 30 + nameSize + u16(localBuf, 28)
                    require(dataOffset + item.compressed <= directoryOffset) { "Compressed range outside archive" }
                    intervals += item.localOffset to dataOffset + item.compressed
                    dataOffsets[idx] = dataOffset
                }

                // Preserve original Central Directory iteration order.
                val result = linkedMapOf<String, Entry>()
                for (idx in pending.indices) {
                    val item = pending[idx]
                    if (!item.directory) {
                        result[item.key] = Entry(item.key, item.size, item.compressed, item.crc, item.method, dataOffsets[idx], item.legacyName)
                    }
                }
                val files = result.keys.map { Normalizer.normalize(it, Normalizer.Form.NFC) }.toSet()
                for (path in paths) {
                    val parts = path.split('/')
                    for (depth in 1 until parts.size) require(parts.take(depth).joinToString("/") !in files) { "File/directory collision" }
                }
                intervals.zipWithNext().forEach { (a, b) -> require(a.second <= b.first) { "Overlapping archive entries" } }
                result
            }
            return ParsedArchive(entries, sourceLength)
        }

        fun validateKey(key: String): String {
            require(key.isNotEmpty() && key.length <= 1024 && !key.startsWith('/') &&
                key.none { it == '\\' || it == ':' || it == '%' || it == '?' || it == '#' || it.code < 32 || it.code == 127 }) { "Unsafe archive path" }
            val parts = key.split('/')
            require(parts.size <= 32 && parts.none { it.isEmpty() || it == "." || it == ".." }) { "Unsafe archive path" }
            return key
        }
        private fun u16(b: ByteArray, p: Int) = (b[p].toInt() and 255) or ((b[p + 1].toInt() and 255) shl 8)
        private fun u32(b: ByteArray, p: Int) = u16(b, p).toLong() or (u16(b, p + 2).toLong() shl 16)
    }
}
