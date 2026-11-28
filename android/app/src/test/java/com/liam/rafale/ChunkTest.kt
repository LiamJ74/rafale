package com.liam.rafale

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Téléchargement direct par morceaux : logique pure, puis envois réels (RAFALE_IT=1). */
class ChunkTest {
    @Test fun chunkPlan() {
        val g = 1L shl 30
        assertEquals(1 to g - 1, chunkAt(0, 200L * g))
        assertEquals(2 to 2 * g - 1, chunkAt(g, 200L * g))
        assertEquals(200 to 200 * g - 1, chunkAt(199 * g, 200L * g))
        assertEquals(3 to 2 * g + 9, chunkAt(2 * g, 2 * g + 10))   // dernier morceau court
        assertEquals(200, chunkCount(200L * g))
        assertEquals(201, chunkCount(200L * g + 1))
        assertEquals(1, chunkCount(5))
        // reprise : le premier morceau non confirmé est celui de l'offset confirmé
        assertEquals(4, chunkAt(3 * g, 10 * g).first)
    }

    @Test fun appendResume() {
        assertEquals(0, appendSkip(100, 100, 50))     // rien du morceau sur le serveur
        assertEquals(20, appendSkip(120, 100, 50))    // coupé au milieu
        assertEquals(50, appendSkip(150, 100, 50))    // déjà entier (coupure avant confirmation)
        assertEquals(50, appendSkip(999, 100, 50))
        val e = runCatching { appendSkip(80, 100, 50) }.exceptionOrNull()
        assertEquals(Reason.NOT_FOUND, (e as CloudException).reason)   // état distant perdu
    }

    @Test fun propfindParsing() {
        val nc = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns"><d:response>
            <d:href>/remote.php/dav/files/u/a.bin</d:href><d:propstat><d:prop><d:getcontentlength>1073741837</d:getcontentlength>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        assertEquals(1_073_741_837L, Http.davLength(nc))
        val apache = """<D:multistatus xmlns:D="DAV:"><D:response><D:propstat><D:prop>
            <lp1:getcontentlength xmlns:lp1="DAV:">12</lp1:getcontentlength></D:prop></D:propstat></D:response></D:multistatus>"""
        assertEquals(12L, Http.davLength(apache))
        assertEquals(7L, Http.davLength("<multistatus xmlns=\"DAV:\"><getcontentlength> 7 </getcontentlength></multistatus>"))
        assertEquals(null, Http.davLength("<d:prop><d:getcontentlength/></d:prop>"))
    }

    @Test fun rawResponseParsing() {
        val r = Http.parse(("HTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\nX-A: b\r\n\r\n" +
            "5\r\nhéll\r\n3;x=1\r\no!!\r\n0\r\n\r\n").toByteArray(Charsets.UTF_8))
        assertEquals(207, r.code)
        assertEquals("b", r.header("x-a"))
        assertEquals("héllo!!", r.body)
        assertEquals(204, Http.parse("HTTP/1.1 204 No Content\r\n\r\n".toByteArray()).code)
    }

    /** Serveur HTTP local avec Range : un morceau téléchargé en connexions segmentées, puis repris. */
    @Test fun engineFetchRange(): Unit = runBlocking {
        val data = ByteArray(5 shl 20).also { java.util.Random(7).nextBytes(it) }
        var ranged = 0
        // serveur HTTP minimal : une requête par connexion, Range « bytes=a-b »
        val srv = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        Thread {
            while (!srv.isClosed) {
                val c = runCatching { srv.accept() }.getOrNull() ?: break
                Thread {
                    c.use { sock ->
                        val head = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1).let { r ->
                            generateSequence { r.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                        }
                        val m = head.firstNotNullOfOrNull { Regex("(?i)^range: bytes=(\\d+)-(\\d*)").find(it) }
                        val a = m?.groupValues?.get(1)?.toInt() ?: 0
                        val b = m?.groupValues?.get(2)?.toIntOrNull() ?: (data.size - 1)
                        if (m != null) synchronized(this@ChunkTest) { ranged++ }
                        val h = (if (m != null) "HTTP/1.1 206 Partial\r\nContent-Range: bytes $a-$b/${data.size}\r\n" else "HTTP/1.1 200 OK\r\n") +
                            "Content-Length: ${b - a + 1}\r\nConnection: close\r\n\r\n"
                        runCatching { sock.getOutputStream().apply { write(h.toByteArray()); write(data, a, b - a + 1); flush() } }
                    }
                }.start()
            }
        }.apply { isDaemon = true }.start()
        try {
            val t = Task("t", "http://127.0.0.1:${srv.localPort}/f.bin", "f.bin", "/tmp", connections = 4)
            t.total = data.size.toLong()
            val f = File.createTempFile("rafale-chunk", ".part").apply { delete(); deleteOnExit() }
            // 2e morceau de 2 Mio : [2 Mio, 4 Mio - 1]
            val a = 2L shl 20; val e = (4L shl 20) - 1
            Engine(t) {}.fetchRange(a, e, f) {}
            assertArrayEquals(data.copyOfRange(a.toInt(), e.toInt() + 1), f.readBytes())
            assertTrue(ranged >= 2)
            // reprise : segments à moitié faits (fichier présent) → seuls les octets manquants sont redemandés
            synchronized(t.segments) { t.segments.clear(); t.segments.add(Segment(a, e, a + (1 shl 20))) }
            f.writeBytes(f.readBytes().copyOf((1 shl 20)) + ByteArray(1 shl 20))
            Engine(t) {}.fetchRange(a, e, f) {}
            assertArrayEquals(data.copyOfRange(a.toInt(), e.toInt() + 1), f.readBytes())
            f.delete()
        } finally { srv.close() }
    }

    // MARK: envois réels par morceaux (serveurs locaux, voir scratchpad)

    private fun env(k: String) = System.getenv(k) ?: ""
    private fun bytes(n: Int) = ByteArray(n).also { java.util.Random(n.toLong()).nextBytes(it) }

    /**
     * Envoie [data] en morceaux de [cs] octets comme le fait Engine : coupure au milieu du 2e morceau puis reprise,
     * renvoi d'un morceau déjà confirmé (coupure avant persistance), vérifie le contenu final via [fetch].
     */
    private fun chunked(b: Backend, key: String, data: ByteArray, cs: Long, fetch: (String) -> ByteArray) {
        val total = data.size.toLong()
        val r = Resume(method = null)
        val tmp = File.createTempFile("rafale-chunk", ".bin").apply { deleteOnExit() }
        var off = 0L
        var cut = false; var resent = false
        while (off < total) {
            val (part, e) = chunkAt(off, total, cs)
            tmp.writeBytes(data.copyOfRange(off.toInt(), e.toInt() + 1))
            if (part == 2 && !cut) {
                cut = true
                val x = runCatching { b.putChunk(tmp, key, part, off, total, r) { if (it > 1000) throw java.io.IOException("coupure") } }
                assertTrue(x.isFailure)
            }
            b.putChunk(tmp, key, part, off, total, r) {}
            if (part == 2 && !resent) { resent = true; b.putChunk(tmp, key, part, off, total, r) {} }
            off = e + 1
        }
        tmp.delete()
        val got = fetch(key)
        assertEquals(data.size, got.size)
        assertArrayEquals(data, got)
        println("${b.javaClass.simpleName} ${r.method ?: ""} : $total octets en ${chunkCount(total, cs)} morceaux OK")
        b.delete(key)
    }

    /** Abandon : rien ne doit rester côté serveur. */
    private fun aborted(b: Backend, key: String, cs: Int, gone: (String) -> Boolean, method: String? = null) {
        val r = Resume(method = method)
        val tmp = File.createTempFile("rafale-chunk", ".bin").apply { writeBytes(bytes(cs)); deleteOnExit() }
        b.putChunk(tmp, key, 1, 0, 3L * cs, r) {}
        b.abort(key, r)
        tmp.delete()
        assertTrue("fichier partiel resté", gone(key))
    }

    private fun get(url: String, auth: Map<String, String> = emptyMap()): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        auth.forEach { (k, v) -> c.setRequestProperty(k, v) }
        val code = c.responseCode
        return code to (if (code < 400) c.inputStream.readBytes() else ByteArray(0))
    }

    @Test fun s3Chunked() {
        assumeTrue(env("MINIO_PORT").isNotEmpty())
        val s = Storage(kind = Kind.S3, endpoint = "http://127.0.0.1:${env("MINIO_PORT")}", bucket = "rafale",
            accessKey = "rafaleadmin", folder = "direct")
        val b = S3Backend(s, "rafalesecret")
        chunked(b, s.key("gros fichier.bin"), bytes((12 shl 20) + 333), 5L shl 20) { get(b.link(it)).second }
        // multipart abandonné : plus d'envoi en cours listé
        val key = s.key("abandon.bin")
        val r = Resume()
        val tmp = File.createTempFile("rafale-chunk", ".bin").apply { writeBytes(bytes(5 shl 20)) }
        b.putChunk(tmp, key, 1, 0, 15L shl 20, r) {}
        assertTrue(r.uploadId != null)
        b.abort(key, r)
        tmp.delete()
        assertEquals(null, r.uploadId)
    }

    private fun dav(url: String, user: String, pass: String, expect: String, folder: String = "direct/sous dossier") {
        val s = Storage(kind = Kind.WEBDAV, url = url, user = user, folder = folder)
        val tmp = createTempDir()
        val m = WebDavBackend(s, pass).detectChunking(tmp)
        tmp.deleteRecursively()
        println("WebDAV $url → $m")
        assertEquals(expect, m)
        if (m == WebDavBackend.NONE) return
        val b = WebDavBackend(s.copy(chunkMethod = m), pass)
        val auth = mapOf("Authorization" to "Basic " + java.util.Base64.getEncoder().encodeToString("$user:$pass".toByteArray()))
        val cs = if (m == WebDavBackend.NEXTCLOUD) 5L shl 20 else 1L shl 20
        chunked(b, s.key("vidéo directe.bin"), bytes((2 * cs + 4321).toInt()), cs) { get(b.link(it), auth).second }
        aborted(b, s.key("abandon.bin"), cs.toInt(), { get(b.link(it), auth).first == 404 })
    }

    @Test fun webdavApache() { assumeTrue(env("APACHE_DAV").isNotEmpty()); dav(env("APACHE_DAV"), "rafale", "davpass", WebDavBackend.RANGE) }
    @Test fun webdavSabre() { assumeTrue(env("SABRE_DAV").isNotEmpty()); dav(env("SABRE_DAV"), "rafale", "davpass", WebDavBackend.PATCH) }
    @Test fun webdavRclone() { assumeTrue(env("RCLONE_DAV").isNotEmpty()); dav(env("RCLONE_DAV"), "rafale", "davpass", WebDavBackend.NONE) }
    @Test fun webdavNextcloud() {
        assumeTrue(env("NC_DAV").isNotEmpty())
        dav(env("NC_DAV"), "rafale", env("NC_PASS"), WebDavBackend.NEXTCLOUD, "Rafale/sous dossier")
    }

    @Test fun ftpChunked() {
        assumeTrue(env("FTP_PORT").isNotEmpty())
        val root = File(env("FTP_ROOT"))
        val s = Storage(kind = Kind.FTP, host = "127.0.0.1", port = env("FTP_PORT").toInt(), user = "rafale", folder = "/direct/sous dossier")
        val b = FtpBackend(s, "ftppass")
        chunked(b, s.key("fichier direct.bin"), bytes((3 shl 20) + 77), 1L shl 20) { File(root, it).readBytes() }
        aborted(b, s.key("abandon.bin"), 1 shl 20, { !File(root, it).exists() })
    }

    @Test fun sftpChunked() {
        assumeTrue(env("SSH_PW_PORT").isNotEmpty())
        val root = File(env("SSH_PW_ROOT"))
        val s = Storage(kind = Kind.SFTP, host = "127.0.0.1", port = env("SSH_PW_PORT").toInt(), user = "rafale", folder = "direct/sous dossier")
        val b = SshBackend(s, "sshpass") {}
        chunked(b, s.key("fichier direct.bin"), bytes((3 shl 20) + 77), 1L shl 20) { File(root, it).readBytes() }
        aborted(b, s.key("abandon.bin"), 1 shl 20, { !File(root, it).exists() })
    }
}
