package com.liam.rafale

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.URI
import kotlin.concurrent.thread
import java.net.URLDecoder

/** Faux serveur de l'API kDrive (sessions d'envoi, recherche par nom, liste, suppression). */
class KDriveTest {
    private class Session(val dir: String, val name: String, val total: Long, val count: Int, val chunks: MutableMap<Int, ByteArray> = sortedMapOf())

    private val files = mutableMapOf<String, ByteArray>()     // chemin → contenu
    private val dirs = mutableSetOf("")
    private val ids = mutableMapOf("" to 1L)
    private val sessions = mutableMapOf<String, Session>()
    val chunkNumbers = mutableListOf<Int>()
    private val server = ServerSocket(0)
    private val api get() = "http://127.0.0.1:${server.localPort}"

    /** Requête reçue par le mini serveur HTTP (une requête par connexion). */
    private class Req(val requestMethod: String, val requestURI: URI, val headers: Map<String, String>, val requestBody: ByteArray) {
        var code = 500; var text = ""
        fun reply(c: Int, t: String) { code = c; text = t }
    }

    private fun id(p: String) = ids.getOrPut(p) { ids.size + 1L }
    private fun mkdirs(p: String) { var c = ""; for (n in p.split('/').filter { it.isNotEmpty() }) { c = if (c.isEmpty()) n else "$c/$n"; dirs += c; id(c) } }
    private fun put(dir: String, name: String, b: ByteArray): Long { mkdirs(dir); val p = if (dir.isEmpty()) name else "$dir/$name"; files[p] = b; return id(p) }
    private fun ok(data: Any?) = JSONObject().put("result", "success").put("data", data ?: JSONObject.NULL).toString()

    init {
        thread(isDaemon = true) { while (!server.isClosed) { val sock = runCatching { server.accept() }.getOrNull() ?: break; sock.use { c ->
            val inp = c.getInputStream().buffered()
            fun line() = generateSequence { inp.read().takeIf { it >= 0 && it != '\n'.code } }.map { it.toChar() }.joinToString("").trimEnd('\r')
            val (m, target) = line().split(" ").let { it[0] to it[1] }
            val h = generateSequence { line().takeIf { it.isNotEmpty() } }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            val body = ByteArray(h["content-length"]?.toInt() ?: 0).also { var o = 0; while (o < it.size) o += inp.read(it, o, it.size - o) }
            val x = Req(m, URI(target), h, body)
            handle(x)
            val b = x.text.toByteArray()
            c.getOutputStream().apply { write("HTTP/1.1 ${x.code} X\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray() + b); flush() }
        } } }
    }

    private fun handle(x: Req) {
        run {
            val q = (x.requestURI.rawQuery ?: "").split('&').filter { '=' in it }
                .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val body = x.requestBody
            val path = x.requestURI.path
            val (code, text) = when {
                x.headers["authorization"] != "Bearer tok" -> 401 to """{"result":"error","error":{"code":"not_authorized"}}"""
                path.endsWith("/upload/session/start") -> {
                    val o = JSONObject(String(body))
                    val t = "t${sessions.size}"
                    sessions[t] = Session(o.optString("directory_path"), o.getString("file_name"), o.getLong("total_size"), o.getInt("total_chunks"))
                    200 to ok(JSONObject().put("token", t).put("upload_url", api))
                }
                path.endsWith("/chunk") -> {
                    val s = sessions[path.split('/')[6]] ?: return@run x.reply(404, """{"result":"error","error":{"code":"upload_session_not_found"}}""")
                    val n = q.getValue("chunk_number").toInt()
                    assertEquals(q.getValue("chunk_size").toInt(), body.size)
                    chunkNumbers += n; s.chunks[n] = body
                    200 to ok(JSONObject())
                }
                path.endsWith("/finish") -> {
                    val s = sessions.remove(path.split('/')[6])!!
                    assertEquals((1..s.count).toList(), s.chunks.keys.toList())
                    val all = s.chunks.values.fold(ByteArray(0)) { a, b -> a + b }
                    assertEquals(s.total, all.size.toLong())
                    200 to ok(JSONObject().put("file", JSONObject().put("id", put(s.dir, s.name, all))))
                }
                path.matches(Regex("/2/drive/42/upload/session/.*")) && x.requestMethod == "DELETE" -> { sessions.remove(path.substringAfterLast('/')); 200 to ok(true) }
                path == "/3/drive/42/upload" -> {
                    assertEquals(q.getValue("total_size").toInt(), body.size)
                    200 to ok(JSONObject().put("id", put(q["directory_path"] ?: "", q.getValue("file_name"), body)))
                }
                path.endsWith("/name") -> {
                    val parent = ids.entries.first { it.value == path.split('/')[5].toLong() }.key
                    val p = if (parent.isEmpty()) q.getValue("name") else "$parent/${q.getValue("name")}"
                    if (p in files || p in dirs) 200 to ok(JSONObject().put("id", id(p))) else 404 to """{"result":"error","error":{"code":"object_not_found"}}"""
                }
                path.endsWith("/files") && x.requestMethod == "GET" -> {
                    val parent = ids.entries.first { it.value == path.split('/')[5].toLong() }.key
                    val kids = JSONArray()
                    fun child(p: String) = p.substringBeforeLast('/', "") == parent && p.isNotEmpty()
                    dirs.filter(::child).forEach { kids.put(JSONObject().put("name", it.substringAfterLast('/')).put("type", "dir")) }
                    files.keys.filter(::child).forEach { kids.put(JSONObject().put("name", it.substringAfterLast('/')).put("type", "file")) }
                    200 to ok(kids)
                }
                x.requestMethod == "DELETE" -> { val p = ids.entries.first { it.value == path.substringAfterLast('/').toLong() }.key; files.remove(p); 200 to ok(true) }
                else -> 400 to """{"result":"error","error":{"code":"bad"}}"""
            }
            x.reply(code, text)
        }
    }

    @After fun stop() = server.close()

    private fun backend(token: String = "tok", folder: String = "a/b") =
        KDriveBackend(Storage(kind = Kind.KDRIVE, driveId = "42", folder = folder), token, api, size = 2)
    private fun tmp(b: ByteArray) = File.createTempFile("kdrive", ".bin").apply { writeBytes(b); deleteOnExit() }

    @Test fun smallUploadListAndDelete() {
        val s = Storage(kind = Kind.KDRIVE, driveId = "42", folder = "a/b")
        val b = backend()
        b.upload(tmp("x".toByteArray()), s.key("x.txt"), Resume()) {}
        assertEquals("x", String(files.getValue("a/b/x.txt")))
        assertEquals(listOf("a"), b.dirs(""))
        assertEquals(listOf("b"), b.dirs("a"))
        b.delete("a/b/x.txt")
        assertTrue("a/b/x.txt" !in files)
    }

    @Test fun bigUploadUsesSession() {
        backend().upload(tmp("hello".toByteArray()), "big.bin", Resume()) {}
        assertEquals("hello", String(files.getValue("big.bin")))
        assertEquals(listOf(1, 2, 3), chunkNumbers)
    }

    /** Téléchargement direct : morceaux Engine de 4 octets, numérotés globalement en morceaux kDrive de 2. */
    @Test fun directChunksNumberedGlobally() {
        val data = "0123456789".toByteArray()
        val b = backend()
        val r = Resume()
        var off = 0
        var part = 1
        while (off < data.size) {
            val end = minOf(data.size, off + 4)
            b.putChunk(tmp(data.copyOfRange(off, end)), "d/f.bin", part++, off.toLong(), data.size.toLong(), r) {}
            off = end
        }
        assertEquals(listOf(1, 2, 3, 4, 5), chunkNumbers)
        assertEquals("0123456789", String(files.getValue("d/f.bin")))
        assertEquals(null, r.uploadId)
    }

    /** Lien direct : id renvoyé par /upload (data.id) et par /finish (data.file.id) ; repli sur l'accueil du drive. */
    @Test fun directLinkUsesFileId() {
        val b = backend()
        val small = Resume()
        b.upload(tmp("x".toByteArray()), "a/x.txt", small) {}
        assertEquals("https://ksuite.infomaniak.com/kdrive/app/drive/42/redirect/${ids.getValue("a/x.txt")}", b.link("a/x.txt", small.fileId))
        val big = Resume()
        b.upload(tmp("hello".toByteArray()), "big.bin", big) {}
        assertEquals(ids.getValue("big.bin").toString(), big.fileId)
        assertEquals("https://ksuite.infomaniak.com/kdrive/app/drive/42", b.link("big.bin", null))
    }

    @Test fun lostSessionIsNotFound() {
        val e = runCatching { backend().putChunk(tmp(ByteArray(4)), "f", 2, 4, 8, Resume(uploadId = "gone\n$api")) {} }.exceptionOrNull()
        assertEquals(Reason.NOT_FOUND, (e as CloudException).reason)
    }

    @Test fun badToken() {
        val e = runCatching { backend("nope").dirs("") }.exceptionOrNull()
        assertEquals(Reason.AUTH, (e as CloudException).reason)
    }
}
