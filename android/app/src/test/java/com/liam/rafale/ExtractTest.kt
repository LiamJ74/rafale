package com.liam.rafale

import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExtractTest {
    private val dir = Files.createTempDirectory("extract").toFile().apply { deleteOnExit() }

    private fun zip(name: String, vararg entries: Pair<String, String>) = File(dir, name).apply {
        ZipOutputStream(outputStream()).use { z -> entries.forEach { (n, t) -> z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
    }
    private fun reason(block: () -> Unit) = (runCatching(block).exceptionOrNull() as ExtractException).res

    @Test fun zipBesideArchive() {
        val out = Extract.run(zip("photos.zip", "a.txt" to "A", "sous/b.txt" to "B"))
        assertEquals(File(dir, "photos"), out)
        assertEquals("B", File(out, "sous/b.txt").readText())
        // deuxième fois : dossier voisin numéroté
        assertEquals(File(dir, "photos (1)"), Extract.run(File(dir, "photos.zip")))
    }

    @Test fun zipSlipRefused() {
        assertEquals(R.string.extract_err_unsafe, reason { Extract.run(zip("evil.zip", "ok.txt" to "x", "../../evil.txt" to "x")) })
        assertFalse(File(dir, "evil").exists())          // dossier partiel effacé
        assertFalse(File(dir.parentFile, "evil.txt").exists())
        assertEquals(R.string.extract_err_unsafe, reason { Extract.target(dir, "/etc/passwd") })
        assertEquals(R.string.extract_err_unsafe, reason { Extract.target(dir, "a\\..\\..\\b") })
        assertEquals(R.string.extract_err_unsafe, reason { Extract.target(dir, "C:/x") })
        assertEquals(File(dir, "a/..b/c"), Extract.target(dir, "a/..b/c"))
    }

    @Test fun sevenZ() {
        val f = File(dir, "doc.7z")
        SevenZOutputFile(f).use { z ->
            z.putArchiveEntry(z.createArchiveEntry(File(dir, "x"), "d/x.txt").also { it.isDirectory = false }); z.write("hello".toByteArray()); z.closeArchiveEntry()
        }
        assertEquals("hello", File(Extract.run(f), "d/x.txt").readText())
    }

    @Test fun rar5NotSupported() {
        val f = File(dir, "new.rar").apply { writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00) + ByteArray(64)) }
        assertEquals(R.string.extract_err_rar5, reason { Extract.run(f) })
        assertFalse(File(dir, "new").exists())
    }

    @Test fun multipartIgnored() {
        assertTrue(Extract.multipart(File(dir, "film.part2.rar")))
        assertTrue(Extract.multipart(File(dir, "film.part01.rar")))
        File(dir, "big.z01").writeText("")
        assertTrue(Extract.multipart(File(dir, "big.zip")))
        assertFalse(Extract.multipart(File(dir, "solo.rar")))
        assertTrue(Extract.isArchive("A.ZIP")); assertFalse(Extract.isArchive("a.tar.gz"))
    }
}
