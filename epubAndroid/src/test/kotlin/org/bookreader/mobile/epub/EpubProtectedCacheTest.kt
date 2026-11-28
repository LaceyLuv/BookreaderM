package org.bookreader.mobile.epub

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EpubProtectedCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun zip(vararg entries: Pair<String, String>): File = temporary.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (name, text) ->
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun protectedCacheRoundTripsVerifiesIntegrityAndInvalidatesOnTamper() {
        val cacheDir = temporary.newFolder("epub-cache")
        val chapterHtml = "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>Ch1</title></head><body><p>한글 본문</p></body></html>"
        val file = zip("mimetype" to "application/epub+zip", "OPS/ch1.xhtml" to chapterHtml)
        val archive = BoundedZip(file)
        val sourceHash = sha256(file.readBytes())
        val protectedBytes = EpubContentPolicy.protectXhtml(chapterHtml.toByteArray(Charsets.UTF_8), "OPS/ch1.xhtml")
        val allowed = setOf("mimetype", "OPS/ch1.xhtml")

        val cache = EpubProtectedCache(cacheDir, sourceHash, archive.fingerprint())
        assertNull(cache.tryLoad(archive))

        val stored = requireNotNull(cache.store(allowed, mapOf("OPS/ch1.xhtml" to protectedBytes)))
        assertEquals(allowed, stored.allowed)
        assertArrayEquals(protectedBytes, stored.readVerified("OPS/ch1.xhtml"))

        val reloaded = requireNotNull(cache.tryLoad(archive))
        assertEquals(allowed, reloaded.allowed)
        assertEquals(protectedBytes.size.toLong(), reloaded.protectedSizes()["OPS/ch1.xhtml"])
        assertArrayEquals(protectedBytes, reloaded.readVerified("OPS/ch1.xhtml"))

        // Tampering with a cached chapter fails closed on readVerified and invalidates on reload.
        val cachedFiles = File(cacheDir, "protected-v1").walkTopDown().filter { it.isFile && it.name.endsWith(".xhtml") }.toList()
        assertEquals(1, cachedFiles.size)
        val tampered = cachedFiles.single().readBytes().also { it[0] = (it[0].toInt() xor 1).toByte() }
        cachedFiles.single().writeBytes(tampered)
        assertThrows(IllegalStateException::class.java) { reloaded.readVerified("OPS/ch1.xhtml") }
        assertNull(cache.tryLoad(archive))

        // Different archive fingerprint cannot reuse cached chapters.
        requireNotNull(cache.store(allowed, mapOf("OPS/ch1.xhtml" to protectedBytes)))
        val modifiedFile = zip("mimetype" to "application/epub+zip", "OPS/ch1.xhtml" to chapterHtml.replace("본문", "변경"))
        val modifiedArchive = BoundedZip(modifiedFile)
        val mismatchedCache = EpubProtectedCache(cacheDir, sourceHash, modifiedArchive.fingerprint())
        assertNull(mismatchedCache.tryLoad(modifiedArchive))
    }
}
