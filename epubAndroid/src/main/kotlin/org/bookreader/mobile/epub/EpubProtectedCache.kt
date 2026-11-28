package org.bookreader.mobile.epub

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Bounded, SHA-256-verified derived cache of CSP-protected EPUB XHTML resources.
 * All disk filenames are opaque hex digests (never archive paths). Any corruption or
 * fingerprint mismatch fails closed or invalidates and rebuilds from the verified archive.
 */
internal class EpubProtectedCache(
    cacheDirectory: File,
    private val sourceSha256: String,
    private val archiveFingerprint: String,
) {
    data class ProtectedEntry(val key: String, val fileName: String, val size: Int, val sha256: String)

    class Loaded(
        val allowed: Set<String>,
        val entries: Map<String, ProtectedEntry>,
        private val bookDir: File,
    ) {
        fun protectedSizes(): Map<String, Long> = entries.mapValues { it.value.size.toLong() }

        fun readVerified(key: String, checkCancellation: () -> Unit = {}): ByteArray {
            val meta = requireNotNull(entries[key]) { "Missing cached protected entry" }
            checkCancellation()
            val file = File(bookDir, meta.fileName)
            val length = file.length()
            require(file.isFile && length == meta.size.toLong() && length <= EpubContentPolicy.MAX_MARKUP) {
                "Cached EPUB markup size mismatch"
            }
            val bytes = file.readBytes()
            checkCancellation()
            check(bytes.size == meta.size && sha256Hex(bytes) == meta.sha256) {
                "Cached EPUB markup integrity mismatch"
            }
            return bytes
        }
    }

    private val rootDir = File(cacheDirectory, "protected-v1")
    private val policyHash = sha256Hex("v1:${EpubContentPolicy.CSP}".toByteArray(Charsets.UTF_8))
    private val bookDir = File(rootDir, "$sourceSha256-${policyHash.take(12)}")

    init {
        require(isSha256Hex(sourceSha256)) { "Invalid EPUB source hash" }
        require(isSha256Hex(archiveFingerprint)) { "Invalid EPUB archive fingerprint" }
    }

    fun tryLoad(archive: BoundedZip, checkCancellation: () -> Unit = {}): Loaded? {
        val manifestFile = File(bookDir, MANIFEST_FILE)
        if (!manifestFile.isFile) return null
        return try {
            val length = manifestFile.length()
            require(length in 48L..MAX_MANIFEST_BYTES) { "Invalid manifest size" }
            val raw = manifestFile.readBytes()
            require(raw.size >= 48) { "Truncated manifest" }
            val payloadSize = raw.size - 32
            val actualDigest = MessageDigest.getInstance("SHA-256").apply { update(raw, 0, payloadSize) }.digest()
            val expectedDigest = raw.copyOfRange(payloadSize, raw.size)
            require(MessageDigest.isEqual(actualDigest, expectedDigest)) { "Manifest integrity mismatch" }

            val input = DataInputStream(ByteArrayInputStream(raw, 0, payloadSize))
            require(input.readInt() == MANIFEST_MAGIC) { "Invalid manifest magic" }
            require(input.readInt() == MANIFEST_VERSION) { "Unsupported manifest version" }
            require(input.readUTF() == sourceSha256) { "Source hash mismatch" }
            require(input.readUTF() == policyHash) { "Policy hash mismatch" }
            require(input.readUTF() == archiveFingerprint) { "Archive fingerprint mismatch" }

            val allowedCount = input.readInt()
            require(allowedCount in 1..MAX_ENTRIES) { "Allowed count limit" }
            val allowed = LinkedHashSet<String>(allowedCount)
            repeat(allowedCount) {
                checkCancellation()
                val key = BoundedZip.validateKey(input.readUTF())
                require(key in archive.entries && !key.startsWith("_bookreader_fonts/")) { "Stale allowed key" }
                require(allowed.add(key)) { "Duplicate allowed key" }
            }

            val protectedCount = input.readInt()
            require(protectedCount in 0..MAX_ENTRIES) { "Protected count limit" }
            val entries = LinkedHashMap<String, ProtectedEntry>(protectedCount)
            var totalProtected = 0L
            repeat(protectedCount) {
                checkCancellation()
                val key = BoundedZip.validateKey(input.readUTF())
                val fileName = input.readUTF()
                val size = input.readInt()
                val sha = input.readUTF()
                require(key in archive.entries) { "Unknown protected key" }
                require(fileName == entryFileName(key)) { "Unexpected cache entry filename" }
                require(size in 0..EpubContentPolicy.MAX_MARKUP && isSha256Hex(sha)) { "Invalid protected metadata" }
                totalProtected += size
                require(totalProtected <= MAX_TOTAL_PROTECTED_BYTES) { "Protected cache budget exceeded" }
                val cachedFile = File(bookDir, fileName)
                require(cachedFile.isFile && cachedFile.length() == size.toLong()) { "Missing cached chapter" }
                val content = cachedFile.readBytes()
                checkCancellation()
                require(content.size == size && sha256Hex(content) == sha) { "Cached chapter integrity mismatch" }
                require(entries.put(key, ProtectedEntry(key, fileName, size, sha)) == null) { "Duplicate protected key" }
            }
            require(input.available() == 0) { "Trailing manifest bytes" }

            val expectedHtmlKeys = archive.entries.keys.filterTo(HashSet()) { key ->
                key.substringAfterLast('.', "").lowercase(Locale.ROOT) in HTML_EXTENSIONS
            }
            require(entries.keys == expectedHtmlKeys) { "Protected chapter coverage mismatch" }

            bookDir.setLastModified(System.currentTimeMillis())
            Loaded(allowed, entries, bookDir)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            bookDir.deleteRecursively()
            null
        }
    }

    fun store(
        allowed: Set<String>,
        protectedBytes: Map<String, ByteArray>,
        checkCancellation: () -> Unit = {},
    ): Loaded? {
        val totalBytes = protectedBytes.values.sumOf { it.size.toLong() }
        if (totalBytes > MAX_TOTAL_PROTECTED_BYTES) return null
        if (!rootDir.mkdirs() && !rootDir.isDirectory) return null
        val tempDir = File(rootDir, ".tmp-${UUID.randomUUID()}")
        return try {
            check(tempDir.mkdirs()) { "Unable to create temp cache dir" }
            val entries = LinkedHashMap<String, ProtectedEntry>(protectedBytes.size)
            for ((key, bytes) in protectedBytes) {
                checkCancellation()
                require(bytes.size <= EpubContentPolicy.MAX_MARKUP)
                val fileName = entryFileName(key)
                val sha = sha256Hex(bytes)
                File(tempDir, fileName).writeBytes(bytes)
                entries[key] = ProtectedEntry(key, fileName, bytes.size, sha)
            }
            checkCancellation()
            val payloadOut = ByteArrayOutputStream()
            DataOutputStream(payloadOut).use { out ->
                out.writeInt(MANIFEST_MAGIC)
                out.writeInt(MANIFEST_VERSION)
                out.writeUTF(sourceSha256)
                out.writeUTF(policyHash)
                out.writeUTF(archiveFingerprint)
                out.writeInt(allowed.size)
                for (key in allowed) out.writeUTF(key)
                out.writeInt(entries.size)
                for (entry in entries.values) {
                    out.writeUTF(entry.key)
                    out.writeUTF(entry.fileName)
                    out.writeInt(entry.size)
                    out.writeUTF(entry.sha256)
                }
            }
            val payload = payloadOut.toByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(payload)
            File(tempDir, MANIFEST_FILE).outputStream().use { out ->
                out.write(payload)
                out.write(digest)
            }
            checkCancellation()
            if (bookDir.exists()) bookDir.deleteRecursively()
            if (!tempDir.renameTo(bookDir)) {
                tempDir.deleteRecursively()
                return null
            }
            bookDir.setLastModified(System.currentTimeMillis())
            evictIfNeeded()
            Loaded(allowed.toSet(), entries, bookDir)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            tempDir.deleteRecursively()
            throw cancelled
        } catch (_: Exception) {
            tempDir.deleteRecursively()
            null
        }
    }

    private fun evictIfNeeded() {
        val children = rootDir.listFiles()?.filter { it.isDirectory } ?: return
        val now = System.currentTimeMillis()
        for (dir in children) {
            if (dir.name.startsWith(".tmp-") && now - dir.lastModified() > 300_000L) {
                dir.deleteRecursively()
            }
        }
        val active = children
            .filter { !it.name.startsWith(".tmp-") && it.exists() }
            .sortedByDescending { it.lastModified() }
            .toMutableList()
        var totalSize = active.sumOf { directorySize(it) }
        while (active.size > MAX_CACHED_BOOKS || (totalSize > MAX_TOTAL_CACHE_BYTES && active.size > 1)) {
            val victim = active.removeAt(active.lastIndex)
            if (victim == bookDir) break
            totalSize -= directorySize(victim)
            victim.deleteRecursively()
        }
    }

    private fun directorySize(dir: File): Long =
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    companion object {
        private const val MANIFEST_FILE = "manifest.bin"
        private const val MANIFEST_MAGIC = 0x45504331 // "EPC1"
        private const val MANIFEST_VERSION = 1
        private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
        private const val MAX_ENTRIES = 20_000
        private const val MAX_CACHED_BOOKS = 12
        private const val MAX_TOTAL_PROTECTED_BYTES = 32L * 1024 * 1024
        private const val MAX_TOTAL_CACHE_BYTES = 64L * 1024 * 1024
        private val HTML_EXTENSIONS = setOf("html", "xhtml", "htm")

        private fun entryFileName(key: String): String =
            "${sha256Hex(key.toByteArray(Charsets.UTF_8))}.xhtml"

        private fun isSha256Hex(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
