package com.liam.rafale

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import kotlin.concurrent.thread

/** WebDAV PUT Content-Range : morceau 2+ refusé (NOT_FOUND) si le fichier partiel distant a disparu, sans rien envoyer. */
class WebDavGapTest {
    private var remote: ByteArray? = null        // fichier distant (null = absent)
    private val methods = mutableListOf<String>()
    private val server = ServerSocket(0)

    init {
        thread(isDaemon = true) { while (!server.isClosed) { val sock = runCatching { server.accept() }.getOrNull() ?: break; sock.use { c ->
            val inp = c.getInputStream().buffered()
            fun line() = generateSequence { inp.read().takeIf { it >= 0 && it != '\n'.code } }.map { it.toChar() }.joinToString("").trimEnd('\r')
            val m = line().substringBefore(' ')
            val h = generateSequence { line().takeIf { it.isNotEmpty() } }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            val body = ByteArray(h["content-length"]?.toInt() ?: 0).also { var o = 0; while (o < it.size) o += inp.read(it, o, it.size - o) }
            methods += m
            val (code, text) = when (m) {
                "PROPFIND" -> remote?.let { 207 to "<d:multistatus xmlns:d=\"DAV:\"><d:getcontentlength>${it.size}</d:getcontentlength></d:multistatus>" } ?: (404 to "")
                "HEAD" -> 404 to ""
                "MKCOL" -> 405 to ""
                "PUT" -> {
                    val off = h["content-range"]?.removePrefix("bytes ")?.substringBefore('-')?.toInt() ?: 0
                    val old = if (off == 0) ByteArray(0) else remote!!
                    remote = old.copyOf(maxOf(old.size, off + body.size)).also { body.copyInto(it, off) }
                    201 to ""
                }
                else -> 400 to ""
            }
            val b = text.toByteArray()
            c.getOutputStream().apply { write("HTTP/1.1 $code X\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray() + b); flush() }
        } } }
    }

    @After fun stop() = server.close()

    @Test fun vanishedPartialIsNotFound() {
        val b = WebDavBackend(Storage(kind = Kind.WEBDAV, url = "http://127.0.0.1:${server.localPort}/dav", chunkMethod = WebDavBackend.RANGE), "p")
        val r = Resume()
        fun chunk(t: String) = File.createTempFile("gap", ".bin").apply { writeText(t); deleteOnExit() }
        b.putChunk(chunk("0123"), "f.bin", 1, 0, 10, r) {}
        b.putChunk(chunk("4567"), "f.bin", 2, 4, 10, r) {}
        b.putChunk(chunk("4567"), "f.bin", 2, 4, 10, r) {}        // renvoi d'un morceau déjà écrit : permis
        assertEquals("01234567", String(remote!!))
        remote = null                                              // fichier partiel effacé côté serveur
        methods.clear()
        val e = runCatching { b.putChunk(chunk("89"), "f.bin", 3, 8, 10, r) {} }.exceptionOrNull()
        assertEquals(Reason.NOT_FOUND, (e as CloudException).reason)
        assertEquals(false, "PUT" in methods)
    }
}
