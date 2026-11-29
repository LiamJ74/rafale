package com.liam.rafale

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Navigateur de dossiers : sous-dossiers listés par chaque backend (serveurs locaux, RAFALE_DIRS=1). */
class DirsTest {
    private fun on() = assumeTrue(System.getenv("RAFALE_DIRS") == "1")

    @Test fun paths() {
        assertEquals("a/b", childFolder("a", "b"))
        assertEquals("/srv/x", childFolder("/srv", "x"))
        assertEquals("x", childFolder("", "x"))
        assertEquals("a", parentFolder("a/b"))
        assertEquals("", parentFolder("a"))
        assertEquals("/", parentFolder("/srv"))
    }

    @Test fun webdav() {
        on()
        val b = WebDavBackend(Storage(kind = Kind.WEBDAV, url = "http://127.0.0.1:19080/", user = "u"), "p")
        assertEquals(listOf("a b", "d"), b.dirs(""))
        assertEquals(listOf("c"), b.dirs("a b"))
        assertEquals(emptyList<String>(), b.dirs("a b/c"))
    }

    @Test fun ftp() {
        on()
        val b = FtpBackend(Storage(kind = Kind.FTP, host = "127.0.0.1", port = 19021, user = "u"), "p")
        assertEquals(listOf("x"), b.dirs(""))
        assertEquals(listOf("y"), b.dirs("/x"))
    }

    @Test fun s3() {
        on()
        val s = Storage(kind = Kind.S3, endpoint = "http://127.0.0.1:19000", bucket = "rafale", accessKey = "rafaleadmin")
        val b = S3Backend(s, "rafalesecret")
        val f = File.createTempFile("dirs", ".txt").apply { writeText("x"); deleteOnExit() }
        b.upload(f, "été/sous dossier/f.txt", Resume()) {}
        b.upload(f, "racine.txt", Resume()) {}
        assertEquals(listOf("été"), b.dirs(""))
        assertEquals(listOf("sous dossier"), b.dirs("été"))
    }
}
