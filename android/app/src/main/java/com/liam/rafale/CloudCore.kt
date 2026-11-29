package com.liam.rafale

// Cœur des stockages cloud, sans aucune dépendance Android : testable sur la JVM du Mac (app/src/test).

import com.jcraft.jsch.*
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.TreeMap
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class Kind(val title: String, val defaultPort: Int) {
    S3("S3", 443), WEBDAV("WebDAV", 443), FTP("FTP", 21), SFTP("SFTP", 22), SCP("SCP", 22), KDRIVE("kDrive", 443);
    val isSsh get() = this == SFTP || this == SCP
    val usesHost get() = this == FTP || isSsh
}

/** MANUAL : envoi à la demande · AUTO : après chaque téléchargement · DIRECT : destination de téléchargement. */
enum class Mode { MANUAL, AUTO, DIRECT }

/** Un stockage distant. Le secret (clé secrète, mot de passe, clé privée SSH) n'est jamais ici : voir Secrets. */
data class Storage(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val kind: Kind = Kind.S3,
    // S3 compatible (AWS, Cloudflare R2, Backblaze B2, MinIO…)
    val endpoint: String = "",
    val region: String = "us-east-1",
    val bucket: String = "",
    val accessKey: String = "",
    val pathStyle: Boolean = true,
    // WebDAV
    val url: String = "",
    // kDrive (API Infomaniak) : ID du drive ; le jeton d'API est le secret
    val driveId: String = "",
    // FTP / SFTP / SCP
    val host: String = "",
    val port: Int = 0,
    val tls: Boolean = false,           // FTPS explicite (AUTH TLS)
    val user: String = "",
    // commun : préfixe S3, dossier WebDAV/FTP/SSH
    val folder: String = "",
    val mode: Mode = Mode.MANUAL,
    val autoCategories: Set<String> = emptySet(),   // Category.name ; vide = toutes
    val deleteLocal: Boolean = false,
    val hostKey: String? = null,        // SSH : clé d'hôte (base64) acceptée à la 1re connexion
    val chunkMethod: String = "",       // WebDAV : envoi par morceaux détecté au test (WebDavBackend.NEXTCLOUD…), "" = pas encore testé
) {
    val displayName: String get() = name.ifBlank {
        when (kind) {
            Kind.S3 -> bucket
            Kind.WEBDAV -> runCatching { URI(url.trim()).host }.getOrNull() ?: url
            Kind.KDRIVE -> "kDrive $driveId"
            else -> host
        }
    }

    /** Clé distante : dossier + nom. FTP/SSH gardent un dossier absolu (« /srv/… »), S3/WebDAV sont relatifs. */
    fun key(fileName: String): String {
        val raw = folder.trim()
        val f = if (kind.usesHost) raw.trimEnd('/') else raw.trim('/', ' ')
        return when {
            f.isNotEmpty() -> "$f/$fileName"
            kind.usesHost && raw.startsWith("/") -> "/$fileName"
            else -> fileName
        }
    }

    fun accepts(fileName: String) =
        mode == Mode.AUTO && (autoCategories.isEmpty() || Category.of(fileName).name in autoCategories)
}

/** Dossier distant saisi : sans « . » ni « .. » ni slashes en trop ; garde le « / » initial (chemin absolu FTP/SSH). */
fun cleanFolder(raw: String): String {
    val parts = raw.trim().split('/', '\\').map { it.trim() }.filter { it.isNotEmpty() && it != "." && it != ".." }
    return (if (raw.trim().startsWith("/")) "/" else "") + parts.joinToString("/")
}

enum class Reason { AUTH, DENIED, NOT_FOUND, HTTP, BAD_CONFIG, BAD_RESPONSE, HOST_KEY_CHANGED }

/** Erreur de stockage ; le texte affiché est localisé côté Android à partir de [reason]. */
class CloudException(val reason: Reason, val code: Int = 0, val detail: String? = null) :
    IOException(listOfNotNull(reason.name, code.takeIf { it != 0 }?.toString(), detail).joinToString(" "))

/** État de reprise d'un envoi, persisté avec lui. */
class Resume(
    var uploadId: String? = null,                    // S3 multipart en cours (Nextcloud : dossier d'envoi)
    val etags: MutableList<String> = mutableListOf(), // parties S3 déjà envoyées
    var started: Boolean = false,                    // FTP/SFTP : un essai a déjà écrit côté serveur
    var offset: Long = 0,                            // envoi par morceaux : octets confirmés côté serveur
    var method: String? = null,                      // envoi par morceaux WebDAV : méthode figée au départ
    var fileId: String? = null,                      // kDrive : id du fichier créé (lien direct)
)

/** Téléchargement direct vers un stockage : taille d'un morceau (espace local nécessaire). */
const val DIRECT_CHUNK = 1L shl 30

/** Morceau commençant à [offset] : numéro (1…) et dernier octet inclus. */
fun chunkAt(offset: Long, total: Long, size: Long = DIRECT_CHUNK): Pair<Int, Long> =
    (offset / size).toInt() + 1 to minOf(total, offset + size) - 1
fun chunkCount(total: Long, size: Long = DIRECT_CHUNK) = ((total + size - 1) / size).toInt()

/**
 * Ajout d'un morceau de [size] octets prévu à [base], le serveur ayant déjà [have] octets :
 * nombre d'octets du morceau déjà présents (à sauter). Serveur plus court que [base] = état perdu.
 */
fun appendSkip(have: Long, base: Long, size: Long): Long {
    if (have < base) throw CloudException(Reason.NOT_FOUND, detail = "remote $have < $base")
    return minOf(have - base, size)
}

interface Backend {
    /** Envoie [file] vers [key]. [progress] reçoit le total envoyé ; une exception levée dedans interrompt l'envoi. */
    fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit)
    fun delete(key: String)
    fun link(key: String): String
    /** Abandonne un envoi resté à moitié (parties S3 facturées, fichier partiel d'un envoi par morceaux). */
    fun abort(key: String, resume: Resume) {}
    /**
     * Envoi par morceaux : [chunk] contient les octets [offset, offset + taille) du fichier final [key] de [total] octets,
     * morceau n° [part] (1…). Morceaux dans l'ordre ; un morceau peut être renvoyé (reprise) ; le dernier finalise.
     * NOT_FOUND = état distant perdu (tout reprendre). [progress] : octets du morceau envoyés.
     */
    fun putChunk(chunk: File, key: String, part: Int, offset: Long, total: Long, resume: Resume, progress: (Long) -> Unit): Unit =
        throw UnsupportedOperationException()
    /** Sous-dossiers de [folder] (même forme que Storage.folder ; "" = racine), triés. */
    fun dirs(folder: String): List<String>
}

/** Dossier enfant / parent d'un chemin distant (garde le « / » initial d'un chemin absolu). */
fun childFolder(folder: String, name: String) = cleanFolder(if (folder.isEmpty()) name else "${folder.trimEnd('/')}/$name")
fun parentFolder(folder: String): String {
    val f = cleanFolder(folder)
    val p = f.substringBeforeLast('/', "")
    return if (p.isEmpty() && f.startsWith("/")) "/" else p
}

fun backend(s: Storage, secret: String, onHostKey: (String) -> Unit = {}): Backend = when (s.kind) {
    Kind.S3 -> S3Backend(s, secret)
    Kind.WEBDAV -> WebDavBackend(s, secret)
    Kind.FTP -> FtpBackend(s, secret)
    Kind.SFTP, Kind.SCP -> SshBackend(s, secret, onHostKey)
    Kind.KDRIVE -> KDriveBackend(s, secret)
}

// MARK: - signature AWS SigV4

class SigV4(val accessKey: String, private val secret: String, val region: String, val service: String = "s3") {
    companion object {
        const val UNSIGNED = "UNSIGNED-PAYLOAD"
        private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

        /** Encodage URI strict d'AWS (tout sauf A-Z a-z 0-9 - . _ ~). */
        fun encode(s: String) = buildString {
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                if (c < 128 && c.toChar() in UNRESERVED) append(c.toChar()) else append("%%%02X".format(c))
            }
        }
        /** Idem en gardant les « / » d'une clé. */
        fun encodePath(s: String) = s.split("/").joinToString("/") { encode(it) }
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun sha256Hex(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b))
        private fun hmac(key: ByteArray, s: String): ByteArray =
            Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(s.toByteArray()) }
        private fun dec(s: String) = java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
        fun queryItems(u: URI): List<Pair<String, String>> =
            u.rawQuery?.split("&")?.filter { it.isNotEmpty() }?.map { dec(it.substringBefore('=')) to dec(it.substringAfter('=', "")) }
                ?: emptyList()
        /** Paramètres ré-encodés strictement, triés par clé puis valeur. */
        fun canonicalQuery(items: List<Pair<String, String>>) = items.map { encode(it.first) to encode(it.second) }
            .sortedWith(compareBy({ it.first }, { it.second })).joinToString("&") { "${it.first}=${it.second}" }
    }

    private fun stamps(date: Long): Pair<String, String> {
        val f = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val full = f.format(Date(date))
        return full to full.take(8)
    }

    private fun hostHeader(u: URI) =
        if (u.port == -1 || (u.scheme == "https" && u.port == 443) || (u.scheme == "http" && u.port == 80)) u.host
        else "${u.host}:${u.port}"

    private fun signature(method: String, u: URI, query: List<Pair<String, String>>, headers: Map<String, String>,
                          payload: String, full: String, day: String): Pair<String, String> {
        val h = TreeMap<String, String>()
        headers.forEach { (k, v) -> h[k.lowercase()] = v.trim() }
        h["host"] = hostHeader(u)
        val signed = h.keys.joinToString(";")
        val canonical = listOf(method, u.rawPath.ifEmpty { "/" }, canonicalQuery(query),
            h.entries.joinToString("") { "${it.key}:${it.value}\n" }, signed, payload).joinToString("\n")
        val scope = "$day/$region/$service/aws4_request"
        val toSign = listOf("AWS4-HMAC-SHA256", full, scope, sha256Hex(canonical.toByteArray())).joinToString("\n")
        var k = ("AWS4$secret").toByteArray()
        for (p in listOf(day, region, service, "aws4_request")) k = hmac(k, p)
        return hex(hmac(k, toSign)) to signed
    }

    /** En-têtes à poser (les vôtres + x-amz-date + x-amz-content-sha256 + Authorization). Host est mis par HttpURLConnection. */
    fun sign(method: String, url: String, headers: Map<String, String> = emptyMap(), payload: String = UNSIGNED,
             date: Long = System.currentTimeMillis()): Map<String, String> {
        val u = URI(url)
        val (full, day) = stamps(date)
        val h = headers.toMutableMap()
        if (h.keys.none { it.equals("x-amz-content-sha256", true) }) h["x-amz-content-sha256"] = payload
        h["x-amz-date"] = full
        val (sig, signed) = signature(method, u, queryItems(u), h, payload, full, day)
        h["Authorization"] = "AWS4-HMAC-SHA256 Credential=$accessKey/$day/$region/$service/aws4_request, SignedHeaders=$signed, Signature=$sig"
        return h
    }

    /** URL pré-signée (GET, 7 jours = maximum AWS). */
    fun presign(url: String, method: String = "GET", expires: Int = 604_800, date: Long = System.currentTimeMillis()): String {
        val u = URI(url)
        val (full, day) = stamps(date)
        val q = queryItems(u) + listOf(
            "X-Amz-Algorithm" to "AWS4-HMAC-SHA256",
            "X-Amz-Credential" to "$accessKey/$day/$region/$service/aws4_request",
            "X-Amz-Date" to full, "X-Amz-Expires" to "$expires", "X-Amz-SignedHeaders" to "host",
        )
        val (sig, _) = signature(method, u, q, emptyMap(), UNSIGNED, full, day)
        return url.substringBefore('?') + "?" + canonicalQuery(q) + "&X-Amz-Signature=" + sig
    }
}

// MARK: - HTTP

internal object Http {
    class Resp(val code: Int, val body: String, private val headers: Map<String?, List<String>>) {
        fun header(n: String) = headers.entries.firstOrNull { it.key.equals(n, true) }?.value?.firstOrNull()
    }

    /** Requête HTTP ; avec [file], le corps est lu en streaming depuis [offset] sur [length] octets. */
    fun call(method: String, url: String, headers: Map<String, String>, body: ByteArray? = null,
             file: File? = null, offset: Long = 0, length: Long = 0, progress: ((Long) -> Unit)? = null): Resp {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 20_000
            c.readTimeout = 120_000
            c.instanceFollowRedirects = false
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (file != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(length)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(offset)
                    c.outputStream.use { out ->
                        val buf = ByteArray(256 shl 10)
                        var left = length
                        var sent = 0L
                        while (left > 0) {
                            val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n < 0) throw EOFException()
                            out.write(buf, 0, n)
                            left -= n; sent += n
                            progress?.invoke(sent)
                        }
                    }
                }
            } else if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val text = runCatching { (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() } }
                .getOrNull() ?: ""
            return Resp(code, text, c.headerFields)
        } finally { c.disconnect() }
    }

    /**
     * Méthodes que HttpURLConnection refuse (MKCOL, PROPFIND, MOVE, PATCH) : requête HTTP/1.1 brute sur une socket,
     * corps éventuel ([body] ou [file] depuis [offset] sur [length] octets), réponse lue jusqu'à la fermeture.
     * ponytail: pas de proxy ni de redirection.
     */
    fun raw(method: String, url: String, headers: Map<String, String>, body: ByteArray? = null,
            file: File? = null, offset: Long = 0, length: Long = 0, progress: ((Long) -> Unit)? = null): Resp {
        val u = URI(url)
        val https = u.scheme == "https"
        val port = if (u.port != -1) u.port else if (https) 443 else 80
        val sock: Socket = if (https) (SSLSocketFactory.getDefault().createSocket(u.host, port) as SSLSocket).apply {
            sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            startHandshake()
        } else Socket(u.host, port)
        sock.use { s ->
            s.soTimeout = 120_000
            val host = if (u.port == -1) u.host else "${u.host}:${u.port}"
            val len = if (file != null) length else body?.size?.toLong() ?: 0
            val path = u.rawPath.ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
            val req = buildString {
                append("$method $path HTTP/1.1\r\nHost: $host\r\nContent-Length: $len\r\nConnection: close\r\n")
                headers.forEach { (k, v) -> append("$k: $v\r\n") }
                append("\r\n")
            }
            val out = s.getOutputStream().buffered(256 shl 10)
            out.write(req.toByteArray())
            if (file != null) RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                val buf = ByteArray(256 shl 10)
                var left = length
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw EOFException()
                    out.write(buf, 0, n); left -= n
                    progress?.invoke(length - left)
                }
            } else body?.let(out::write)
            out.flush()
            return parse(s.getInputStream().readBytes())
        }
    }

    /** Réponse HTTP/1.1 complète (statut, en-têtes, corps éventuellement « chunked »). */
    fun parse(r: ByteArray): Resp {
        val text = String(r, Charsets.ISO_8859_1)
        val end = text.indexOf("\r\n\r\n").takeIf { it >= 0 } ?: throw CloudException(Reason.BAD_RESPONSE)
        val lines = text.substring(0, end).split("\r\n")
        val code = lines[0].split(" ").getOrNull(1)?.toIntOrNull() ?: throw CloudException(Reason.BAD_RESPONSE, detail = lines[0])
        val headers = lines.drop(1).filter { ':' in it }
            .groupBy({ it.substringBefore(':').trim() as String? }, { it.substringAfter(':').trim() })
        var body = text.substring(end + 4)
        if (headers.entries.any { it.key.equals("Transfer-Encoding", true) && it.value.any { v -> v.contains("chunked", true) } }) {
            val sb = StringBuilder()
            var i = 0
            while (true) {
                val eol = body.indexOf("\r\n", i).takeIf { it >= 0 } ?: break
                val n = body.substring(i, eol).substringBefore(';').trim().toIntOrNull(16) ?: break
                if (n == 0) break
                sb.append(body, eol + 2, minOf(body.length, eol + 2 + n)); i = eol + 2 + n + 2
            }
            body = sb.toString()
        }
        return Resp(code, String(body.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8), headers)
    }

    /** getcontentlength d'une réponse PROPFIND (préfixe d'espace de noms quelconque). */
    fun davLength(xml: String) =
        Regex("<(?:[\\w-]+:)?getcontentlength\\b[^>]*>\\s*(\\d+)\\s*<", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)?.toLong()

    fun tag(name: String, body: String) = Regex("<$name>([^<]*)</$name>").find(body)?.groupValues?.get(1)

    fun error(code: Int, body: String) = when (code) {
        401 -> CloudException(Reason.AUTH, code)
        403 -> CloudException(Reason.DENIED, code, tag("Message", body))
        404 -> CloudException(Reason.NOT_FOUND, code)
        else -> CloudException(Reason.HTTP, code,
            listOfNotNull(tag("Code", body), tag("Message", body)).joinToString(" : ").ifEmpty { null })
    }
}

// MARK: - S3

class S3Backend(
    private val s: Storage, secret: String,
    /** Au-delà : multipart. ponytail: seuil fixe (comme sur Mac), à exposer si un fournisseur limite plus bas. */
    private val threshold: Long = 100L shl 20,
    private val partMin: Long = 16L shl 20,
) : Backend {
    private val signer = SigV4(s.accessKey.trim(), secret, s.region.trim().ifEmpty { "us-east-1" })

    fun url(key: String, query: List<Pair<String, String>> = emptyList()): String {
        var e = s.endpoint.trim().trimEnd('/')
        if (!e.contains("://")) e = "https://$e"
        val u = runCatching { URI(e) }.getOrNull()
        val bucket = s.bucket.trim()
        if (u?.host.isNullOrEmpty() || bucket.isEmpty()) throw CloudException(Reason.BAD_CONFIG)
        val port = if (u!!.port == -1) "" else ":${u.port}"
        val k = SigV4.encodePath(key)
        val base = if (s.pathStyle) "${u.scheme}://${u.host}$port/${SigV4.encode(bucket)}/$k"
                   else "${u.scheme}://$bucket.${u.host}$port/$k"
        return if (query.isEmpty()) base
               else base + "?" + query.joinToString("&") { "${SigV4.encode(it.first)}=${SigV4.encode(it.second)}" }
    }

    private fun req(method: String, url: String, body: ByteArray? = null, file: File? = null, off: Long = 0,
                    len: Long = 0, progress: ((Long) -> Unit)? = null): Http.Resp {
        val payload = if (body != null) SigV4.sha256Hex(body) else SigV4.UNSIGNED
        val r = Http.call(method, url, signer.sign(method, url, payload = payload), body, file, off, len, progress)
        if (r.code !in 200..299) throw Http.error(r.code, r.body)
        return r
    }

    override fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit) {
        val size = file.length()
        if (size <= threshold) { req("PUT", url(key), file = file, len = size, progress = progress); return }
        // multipart : parties de 16 Mio (plus si > 10 000 parties) ; les parties déjà envoyées sont gardées pour la reprise
        val partSize = maxOf(partMin, (size + 9_999) / 10_000)
        val id = resume.uploadId ?: create(key, resume)
        var offset = resume.etags.size * partSize
        progress(offset)
        try {
            while (offset < size) {
                val n = resume.etags.size + 1
                val len = minOf(partSize, size - offset)
                val base = offset
                val r = req("PUT", url(key, listOf("partNumber" to "$n", "uploadId" to id)), file = file, off = offset,
                    len = len) { progress(base + it) }
                resume.etags += r.header("ETag") ?: ""
                offset += len
            }
            complete(key, id, resume.etags)
        } catch (e: CloudException) {
            // envoi inconnu du serveur (expiré, annulé) : le prochain essai repart de zéro
            if (e.reason == Reason.NOT_FOUND) { resume.uploadId = null; resume.etags.clear() }
            throw e
        }
        resume.uploadId = null; resume.etags.clear()
    }

    private fun create(key: String, resume: Resume): String {
        val r = req("POST", url(key, listOf("uploads" to "")), body = ByteArray(0))
        return (Http.tag("UploadId", r.body) ?: throw CloudException(Reason.BAD_RESPONSE)).also {
            resume.uploadId = it; resume.etags.clear()
        }
    }

    private fun complete(key: String, id: String, etags: List<String>) {
        val xml = "<CompleteMultipartUpload>" + etags.mapIndexed { i, e ->
            "<Part><PartNumber>${i + 1}</PartNumber><ETag>$e</ETag></Part>"
        }.joinToString("") + "</CompleteMultipartUpload>"
        val r = req("POST", url(key, listOf("uploadId" to id)), body = xml.toByteArray())
        // S3 peut répondre 200 avec une erreur dans le corps
        if (Http.tag("Code", r.body) != null) throw Http.error(500, r.body)
    }

    /** Un morceau = une partie multipart (≥ 5 Mio sauf la dernière : DIRECT_CHUNK convient, 10 000 parties = 10 Tio). */
    override fun putChunk(chunk: File, key: String, part: Int, offset: Long, total: Long, resume: Resume, progress: (Long) -> Unit) {
        val last = offset + chunk.length() >= total
        // multipart perdu alors que des parties précédentes ne sont plus en local : tout reprendre
        val id = resume.uploadId ?: if (part == 1) create(key, resume) else throw CloudException(Reason.NOT_FOUND)
        try {
            val r = req("PUT", url(key, listOf("partNumber" to "$part", "uploadId" to id)), file = chunk, len = chunk.length(),
                progress = progress)
            while (resume.etags.size < part) resume.etags += ""
            resume.etags[part - 1] = r.header("ETag") ?: ""
            while (resume.etags.size > part) resume.etags.removeAt(resume.etags.size - 1)
            if (last) { complete(key, id, resume.etags); resume.uploadId = null; resume.etags.clear() }
        } catch (e: CloudException) {
            // déjà assemblé (coupure juste après Complete) : le fichier final est là, entier
            if (e.reason == Reason.NOT_FOUND && last && runCatching {
                    Http.call("HEAD", url(key), signer.sign("HEAD", url(key))).header("Content-Length")?.toLong()
                }.getOrNull() == total) { resume.uploadId = null; resume.etags.clear(); return }
            throw e
        }
    }

    override fun abort(key: String, resume: Resume) {
        val id = resume.uploadId ?: return
        runCatching { req("DELETE", url(key, listOf("uploadId" to id))) }
        resume.uploadId = null; resume.etags.clear()
    }

    override fun delete(key: String) { req("DELETE", url(key)) }
    override fun link(key: String) = signer.presign(url(key))

    // ponytail: 1re page (1000 dossiers), suivre ContinuationToken si un jour il en faut plus
    override fun dirs(folder: String): List<String> {
        val prefix = folder.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val body = req("GET", url("", listOf("list-type" to "2", "delimiter" to "/", "prefix" to prefix))).body
        return Regex("<CommonPrefixes>\\s*<Prefix>([^<]*)</Prefix>").findAll(body)
            .map { xmlText(it.groupValues[1]).removePrefix(prefix).trimEnd('/') }.filter { it.isNotEmpty() }.sorted().toList()
    }
}

private fun xmlText(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

// MARK: - WebDAV

class WebDavBackend(private val s: Storage, secret: String) : Backend {
    companion object {
        const val NEXTCLOUD = "nextcloud"       // envoi par morceaux v2 (dossier uploads, MOVE .file)
        const val PATCH = "sabredav"            // PATCH application/x-sabredav-partialupdate
        const val RANGE = "content-range"       // PUT Content-Range (Apache mod_dav)
        const val NONE = "none"
        val CHUNKED = setOf(NEXTCLOUD, PATCH, RANGE)
    }
    private val auth = mapOf("Authorization" to "Basic " + Base64.getEncoder().encodeToString("${s.user}:$secret".toByteArray()))

    fun url(key: String): String {
        val base = s.url.trim().trimEnd('/')
        if (runCatching { URI(base).host }.getOrNull().isNullOrEmpty()) throw CloudException(Reason.BAD_CONFIG)
        return base + "/" + SigV4.encodePath(key)
    }

    private fun ok(r: Http.Resp) = r.also { if (it.code !in 200..299) throw Http.error(it.code, it.body) }

    /** Dossiers manquants un par un (405 = existe déjà ; le PUT dira s'il y a vraiment un souci). */
    private fun mkdirs(key: String) {
        val dirs = key.split("/").dropLast(1).filter { it.isNotEmpty() }
        for (i in dirs.indices) runCatching { Http.raw("MKCOL", url(dirs.take(i + 1).joinToString("/") + "/"), auth) }
    }

    override fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit) {
        mkdirs(key)
        ok(Http.call("PUT", url(key), auth, file = file, length = file.length(), progress = progress))
    }

    /** Dossier d'envoi Nextcloud/ownCloud : …/remote.php/dav/uploads/<utilisateur>/<id>. */
    private fun uploadDir(id: String): String {
        val base = s.url.trim().trimEnd('/')
        val i = base.indexOf("/remote.php/dav")
        if (i < 0) throw CloudException(Reason.BAD_CONFIG)
        // utilisateur de l'URL (…/files/<id>/…) : peut différer de l'identifiant de connexion (e-mail)
        val tail = base.substring(i)
        val user = if (tail.startsWith("/remote.php/dav/files/")) tail.removePrefix("/remote.php/dav/files/").substringBefore('/')
                   else SigV4.encode(s.user)
        return base.substring(0, i) + "/remote.php/dav/uploads/$user/$id"
    }

    override fun putChunk(chunk: File, key: String, part: Int, offset: Long, total: Long, resume: Resume, progress: (Long) -> Unit) {
        val len = chunk.length()
        val last = offset + len >= total
        if (part == 1) mkdirs(key)
        resume.started = true
        val method = resume.method ?: s.chunkMethod
        // PATCH / PUT Content-Range : fichier partiel disparu → Apache comblerait le trou par des zéros sans erreur.
        // Distant plus court que [offset] = état perdu (NOT_FOUND, Engine reprend tout) ; plus long = renvoi d'un morceau, permis.
        if (part > 1 && (method == PATCH || method == RANGE)) appendSkip(size(key) ?: -1, offset, len)
        when (method) {
            NEXTCLOUD -> {
                val dest = mapOf("Destination" to url(key), "OC-Total-Length" to "$total")
                val id = resume.uploadId ?: if (part == 1) "rafale-" + UUID.randomUUID() else throw CloudException(Reason.NOT_FOUND)
                if (resume.uploadId == null) { ok(Http.raw("MKCOL", uploadDir(id), auth + dest)); resume.uploadId = id }
                // morceau renvoyé = écrasé ; dossier disparu (expiré) = 404 → tout reprendre
                ok(Http.call("PUT", uploadDir(id) + "/%05d".format(part), auth + dest, file = chunk, length = len, progress = progress))
                if (last) { ok(Http.raw("MOVE", "${uploadDir(id)}/.file", auth + dest)); resume.uploadId = null }
            }
            // 1er morceau : PUT simple (crée / tronque) ; les suivants écrivent à leur position exacte (renvoi idempotent)
            PATCH -> if (part == 1) upload(chunk, key, resume, progress) else ok(Http.raw("PATCH", url(key), auth + mapOf(
                "Content-Type" to "application/x-sabredav-partialupdate",
                "X-Update-Range" to "bytes=$offset-${offset + len - 1}"), file = chunk, length = len, progress = progress))
            RANGE -> if (part == 1) upload(chunk, key, resume, progress) else ok(Http.call("PUT", url(key),
                auth + ("Content-Range" to "bytes $offset-${offset + len - 1}/*"), file = chunk, length = len, progress = progress))
            else -> throw UnsupportedOperationException()
        }
    }

    override fun abort(key: String, resume: Resume) {
        if (!resume.started) return
        if ((resume.method ?: s.chunkMethod) == NEXTCLOUD) resume.uploadId?.let { runCatching { Http.call("DELETE", uploadDir(it) + "/", auth) } }
        runCatching { delete(key) }
        resume.uploadId = null
    }

    /** Taille distante : PROPFIND Depth 0, sinon HEAD. */
    fun size(key: String): Long? {
        val r = Http.raw("PROPFIND", url(key), auth + mapOf("Depth" to "0", "Content-Type" to "application/xml; charset=utf-8"),
            body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:getcontentlength/></d:prop></d:propfind>""".toByteArray())
        if (r.code == 207) Http.davLength(r.body)?.let { return it }
        return Http.call("HEAD", url(key), auth).takeIf { it.code in 200..299 }?.header("Content-Length")?.toLongOrNull()
    }

    /**
     * Méthode d'envoi par morceaux de ce serveur, VÉRIFIÉE : un petit fichier envoyé en 2 morceaux doit arriver entier
     * (taille et contenu). Essais dans l'ordre Nextcloud/ownCloud, SabreDAV PATCH, PUT Content-Range ; sinon NONE.
     */
    fun detectChunking(tmpDir: File): String {
        val key = s.key(".rafale-chunk-test.bin")
        val nc = s.url.contains("/remote.php/dav")
        for (m in listOfNotNull(NEXTCLOUD.takeIf { nc }, PATCH, RANGE)) {
            // Nextcloud : morceaux de 5 Mo minimum (sauf le dernier)
            val a = ByteArray(if (m == NEXTCLOUD) 5 shl 20 else 7) { ('a' + it % 26).code.toByte() }
            val b = "rafale".toByteArray()
            val f1 = File(tmpDir, "rafale-chunk1").apply { writeBytes(a) }
            val f2 = File(tmpDir, "rafale-chunk2").apply { writeBytes(b) }
            val r = Resume(method = m)
            val good = runCatching {
                putChunk(f1, key, 1, 0, (a.size + b.size).toLong(), r) {}
                putChunk(f2, key, 2, a.size.toLong(), (a.size + b.size).toLong(), r) {}
                size(key) == (a.size + b.size).toLong() &&
                    Http.call("GET", url(key), auth).body == String(a + b)
            }.getOrDefault(false)
            runCatching { abort(key, r) }
            f1.delete(); f2.delete()
            if (good) return m
        }
        return NONE
    }

    override fun delete(key: String) {
        val r = Http.call("DELETE", url(key), auth)
        if (r.code !in 200..299 && r.code != 404) throw Http.error(r.code, r.body)
    }

    /** Lien direct (il faut les identifiants WebDAV pour l'ouvrir). */
    override fun link(key: String) = url(key)

    override fun dirs(folder: String): List<String> {
        val f = folder.trim('/')
        val u = if (f.isEmpty()) s.url.trim().trimEnd('/') + "/" else url(f) + "/"
        val r = Http.raw("PROPFIND", u, auth + mapOf("Depth" to "1", "Content-Type" to "application/xml; charset=utf-8"),
            body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>""".toByteArray())
        if (r.code != 207) throw Http.error(r.code, r.body)
        val self = URI(u).path.trimEnd('/')
        return r.body.split(Regex("<(?:[\\w-]+:)?response\\b")).drop(1)
            .filter { Regex("<(?:[\\w-]+:)?collection\\b").containsMatchIn(it) }
            .mapNotNull { Regex("<(?:[\\w-]+:)?href[^>]*>([^<]*)<").find(it)?.groupValues?.get(1) }
            .map { runCatching { URI(xmlText(it).trim()).path }.getOrDefault(it).trimEnd('/') }
            .filter { it != self && it.isNotEmpty() }
            .map { it.substringAfterLast('/') }.filter { it.isNotEmpty() }.distinct().sorted()
    }
}

// MARK: - FTP / FTPS

class FtpBackend(private val s: Storage, private val secret: String) : Backend {
    private fun <T> session(block: (FTPClient) -> T): T {
        // FTPS explicite ; certificats vérifiés par le magasin du système (pas le contrôle laxiste par défaut de commons-net)
        val c = if (s.tls) FTPSClient(false).apply { trustManager = null; isEndpointCheckingEnabled = true } else FTPClient()
        c.connectTimeout = 20_000
        c.defaultTimeout = 30_000
        c.controlEncoding = "UTF-8"
        try {
            c.connect(s.host.trim(), if (s.port > 0) s.port else 21)
            if (!FTPReply.isPositiveCompletion(c.replyCode)) throw CloudException(Reason.HTTP, c.replyCode, c.replyString?.trim())
            if (!c.login(s.user.ifBlank { "anonymous" }, secret)) throw CloudException(Reason.AUTH, c.replyCode)
            if (c is FTPSClient) { c.execPBSZ(0); c.execPROT("P") }
            c.enterLocalPassiveMode()
            c.setFileType(FTP.BINARY_FILE_TYPE)
            c.soTimeout = 60_000
            return block(c)
        } finally {
            runCatching { if (c.isConnected) c.logout() }
            runCatching { c.disconnect() }
        }
    }

    override fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit) = put(file, key, 0, resume, progress)
    override fun putChunk(chunk: File, key: String, part: Int, offset: Long, total: Long, resume: Resume, progress: (Long) -> Unit) =
        put(chunk, key, offset, resume, progress)
    override fun abort(key: String, resume: Resume) { if (resume.started) runCatching { delete(key) } }

    /** Écrit [file] à la position [base] de [key] : reprend après ce que le serveur a déjà (APPE), sinon écrase (STOR). */
    private fun put(file: File, key: String, base: Long, resume: Resume, progress: (Long) -> Unit): Unit = session { c ->
        val dir = key.substringBeforeLast('/', "")
        if (dir.isNotEmpty()) {
            val parts = dir.split("/")
            for (i in parts.indices) parts.take(i + 1).joinToString("/").takeIf { it.isNotEmpty() }?.let { c.makeDirectory(it) }
        }
        // reprise : seulement si un essai précédent a déjà écrit ce fichier (sinon on écrase)
        val size = file.length()
        val have = if (resume.started || base > 0) runCatching { c.getSize(key)?.trim()?.toLong() }.getOrNull() ?: 0L else 0L
        val off = if (base == 0L && have > size) 0L else appendSkip(have, base, size)
        if (off == size && size > 0) { progress(size); return@session }
        val out = (if (base + off > 0) c.appendFileStream(key) else c.storeFileStream(key))
            ?: throw CloudException(Reason.HTTP, c.replyCode, c.replyString?.trim())
        resume.started = true
        FileInputStream(file).use { inp ->
            inp.channel.position(off)
            out.use { copy(inp, it, off, progress) }
        }
        if (!c.completePendingCommand()) throw CloudException(Reason.HTTP, c.replyCode, c.replyString?.trim())
    }

    override fun delete(key: String): Unit = session { c ->
        if (!c.deleteFile(key) && c.replyCode != 550) throw CloudException(Reason.HTTP, c.replyCode, c.replyString?.trim())
    }

    override fun dirs(folder: String): List<String> = session { c ->
        (c.listDirectories(folder.ifEmpty { null }) ?: emptyArray()).map { it.name.substringAfterLast('/') }
            .filter { it.isNotEmpty() && it != "." && it != ".." }.sorted()
    }

    override fun link(key: String): String {
        val p = if (s.port > 0 && s.port != 21) ":${s.port}" else ""
        return "ftp://${SigV4.encode(s.user)}@${s.host.trim()}$p/${SigV4.encodePath(key.trimStart('/'))}"
    }
}

private fun copy(inp: InputStream, out: java.io.OutputStream, start: Long, progress: (Long) -> Unit) {
    val buf = ByteArray(256 shl 10)
    var total = start
    while (true) {
        val n = inp.read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        total += n
        progress(total)
    }
    out.flush()
}

// MARK: - SFTP / SCP

class SshBackend(private val s: Storage, private val secret: String, private val onHostKey: (String) -> Unit) : Backend {
    companion object {
        /** Empreinte affichable d'une clé d'hôte (format OpenSSH « SHA256:… »). */
        fun fingerprint(b64: String): String = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(b64)))
        private fun q(p: String) = "'" + p.replace("'", "'\\''") + "'"
    }

    /** Clé d'hôte : acceptée et mémorisée la 1re fois, refusée si elle change ensuite. */
    private inner class Repo : HostKeyRepository {
        var seen: String? = null
        var changed = false
        override fun check(host: String?, key: ByteArray?): Int {
            val k = Base64.getEncoder().encodeToString(key)
            return when (s.hostKey) {
                null -> { seen = k; HostKeyRepository.OK }
                k -> HostKeyRepository.OK
                else -> { changed = true; HostKeyRepository.CHANGED }
            }
        }
        override fun add(hostkey: HostKey?, ui: UserInfo?) {}
        override fun remove(host: String?, type: String?) {}
        override fun remove(host: String?, type: String?, key: ByteArray?) {}
        override fun getKnownHostsRepositoryID() = "rafale"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    /** Mot de passe aussi pour « keyboard-interactive » (macOS, PAM). */
    private inner class Ui : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String? = null
        override fun getPassword() = secret
        override fun promptPassword(message: String?) = true
        override fun promptPassphrase(message: String?) = false
        override fun promptYesNo(message: String?) = false
        override fun showMessage(message: String?) {}
        override fun promptKeyboardInteractive(destination: String?, name: String?, instruction: String?,
                                               prompt: Array<out String>?, echo: BooleanArray?) =
            Array(prompt?.size ?: 0) { secret }
    }

    private fun <T> session(block: (Session) -> T): T {
        val j = JSch()
        val key = secret.trim().startsWith("-----BEGIN")
        // ponytail: clé privée sans phrase de passe seulement
        if (key) j.addIdentity("rafale", secret.trim().toByteArray(), null, null)
        val repo = Repo()
        j.hostKeyRepository = repo
        val ss = j.getSession(s.user.trim(), s.host.trim(), if (s.port > 0) s.port else 22)
        if (!key) { ss.setPassword(secret); ss.userInfo = Ui() }
        ss.setConfig("StrictHostKeyChecking", "yes")
        ss.setConfig("PreferredAuthentications", if (key) "publickey" else "password,keyboard-interactive")
        ss.timeout = 60_000
        try {
            ss.connect(20_000)
        } catch (e: JSchException) {
            if (repo.changed) throw CloudException(Reason.HOST_KEY_CHANGED)
            if (e.message?.contains("Auth fail", true) == true || e.message?.contains("Auth cancel", true) == true)
                throw CloudException(Reason.AUTH)
            throw (e.cause as? IOException) ?: IOException(e.message, e)
        }
        repo.seen?.let(onHostKey)
        try { return block(ss) } finally { ss.disconnect() }
    }

    private fun exec(ss: Session, cmd: String): Int {
        val ch = ss.openChannel("exec") as ChannelExec
        ch.setCommand(cmd)
        val out = ch.inputStream
        ch.connect(20_000)
        out.readBytes()
        while (!ch.isClosed) Thread.sleep(20)
        ch.disconnect()
        return ch.exitStatus
    }

    override fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit) = put(file, key, 0, resume, progress)
    /** SFTP seulement : SCP ne sait pas écrire à une position (Cloud.chunkable l'exclut). */
    override fun putChunk(chunk: File, key: String, part: Int, offset: Long, total: Long, resume: Resume, progress: (Long) -> Unit) =
        put(chunk, key, offset, resume, progress)
    override fun abort(key: String, resume: Resume) { if (resume.started) runCatching { delete(key) } }

    private fun put(file: File, key: String, base: Long, resume: Resume, progress: (Long) -> Unit): Unit = session { ss ->
        val dir = key.substringBeforeLast('/', "")
        if (s.kind == Kind.SFTP) {
            val ch = ss.openChannel("sftp") as ChannelSftp
            ch.connect(20_000)
            try {
                if (dir.isNotEmpty()) {
                    val parts = dir.split("/")
                    for (i in parts.indices) parts.take(i + 1).joinToString("/").takeIf { it.isNotEmpty() }
                        ?.let { p -> runCatching { ch.mkdir(p) } }
                }
                // reprise : après ce que le serveur a déjà (seulement si un essai précédent a écrit), sinon on écrase
                val size = file.length()
                val have = if (resume.started || base > 0) runCatching { ch.stat(key).size }.getOrNull() ?: 0L else 0L
                val off = if (base == 0L && have > size) 0L else appendSkip(have, base, size)
                if (off == size && size > 0) { progress(size); return@session }
                var err: Exception? = null
                val mon = object : SftpProgressMonitor {
                    var total = off
                    override fun init(op: Int, src: String?, dest: String?, max: Long) {}
                    override fun count(n: Long) = try { total += n; progress(total); true } catch (e: Exception) { err = e; false }
                    override fun end() {}
                }
                // APPEND : JSch écrit à la taille distante (= base + off), le flux local est déjà décalé d'autant
                val mode = if (base + off > 0) ChannelSftp.APPEND else ChannelSftp.OVERWRITE
                resume.started = true
                try { FileInputStream(file).use { inp -> inp.channel.position(off); ch.put(inp, key, mon, mode) } } catch (e: SftpException) {
                    err?.let { throw it }
                    if (e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED) throw CloudException(Reason.DENIED, detail = e.message)
                    throw CloudException(Reason.HTTP, e.id, e.message)
                }
                err?.let { throw it }
            } finally { ch.disconnect() }
        } else {
            // best-effort : certains serveurs n'acceptent que scp (pas de shell) ; scp dira si le dossier manque
            if (dir.isNotEmpty()) runCatching { exec(ss, "mkdir -p ${q(dir)}") }
            val ch = ss.openChannel("exec") as ChannelExec
            ch.setCommand("scp -t ${q(key)}")
            val out = ch.outputStream
            val inp = ch.inputStream
            ch.connect(20_000)
            try {
                fun ack() {
                    when (val b = inp.read()) {
                        0 -> {}
                        -1 -> throw EOFException()
                        else -> {
                            val msg = generateSequence { inp.read().takeIf { it != -1 && it != '\n'.code } }
                                .map { it.toChar() }.joinToString("")
                            throw CloudException(if (msg.contains("denied", true)) Reason.DENIED else Reason.HTTP, b, msg.trim())
                        }
                    }
                }
                ack()
                out.write("C0644 ${file.length()} ${file.name.replace("\n", " ")}\n".toByteArray()); out.flush()
                ack()
                FileInputStream(file).use { copy(it, out, 0, progress) }
                out.write(0); out.flush()
                ack()
                out.close()
            } finally { ch.disconnect() }
        }
    }

    override fun delete(key: String): Unit = session { ss ->
        if (s.kind == Kind.SFTP) {
            val ch = ss.openChannel("sftp") as ChannelSftp
            ch.connect(20_000)
            try { ch.rm(key) } catch (e: SftpException) {
                if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw CloudException(Reason.HTTP, e.id, e.message)
            } finally { ch.disconnect() }
        } else {
            val code = exec(ss, "rm -f ${q(key)}")
            if (code != 0) throw CloudException(Reason.HTTP, code, "rm")
        }
    }

    override fun dirs(folder: String): List<String> = session { ss ->
        if (s.kind == Kind.SFTP) {
            val ch = ss.openChannel("sftp") as ChannelSftp
            ch.connect(20_000)
            try {
                ch.ls(folder.ifEmpty { "." }).filterIsInstance<ChannelSftp.LsEntry>()
                    .filter { it.attrs.isDir && it.filename != "." && it.filename != ".." }.map { it.filename }.sorted()
            } catch (e: SftpException) { throw CloudException(Reason.HTTP, e.id, e.message) } finally { ch.disconnect() }
        } else {
            // SCP : il faut un shell (ls)
            val ch = ss.openChannel("exec") as ChannelExec
            ch.setCommand("ls -1Ap ${q(folder.ifEmpty { "." })}")
            val out = ch.inputStream
            ch.connect(20_000)
            val text = out.readBytes().decodeToString()
            ch.disconnect()
            text.lines().filter { it.endsWith("/") }.map { it.trimEnd('/') }.filter { it.isNotEmpty() }.sorted()
        }
    }

    override fun link(key: String): String {
        val p = if (s.port > 0 && s.port != 22) ":${s.port}" else ""
        val path = if (key.startsWith("/")) SigV4.encodePath(key) else "/~/" + SigV4.encodePath(key)
        return "${if (s.kind == Kind.SCP) "scp" else "sftp"}://${SigV4.encode(s.user.trim())}@${s.host.trim()}$p$path"
    }
}

// MARK: - kDrive (API Infomaniak)

/**
 * kDrive via l'API officielle (jeton personnel, portée « kDrive »). Envoi par sessions : morceaux de [KDRIVE_CHUNK],
 * numérotés sur tout le fichier ; la session vit 4 h au plus (au-delà : NOT_FOUND, Engine reprend tout une fois).
 * Les chemins sont relatifs à la racine du drive (dossier n° 1) ; les dossiers manquants sont créés par l'API.
 */
class KDriveBackend(private val s: Storage, token: String, private val api: String = "https://api.infomaniak.com",
                    private val size: Long = KDRIVE_CHUNK) : Backend {
    companion object {
        const val KDRIVE_CHUNK = 256L shl 20   // DIRECT_CHUNK en est un multiple ; limite API : 1 Go par morceau
        const val ROOT = 1L
        fun json(v: String) = org.json.JSONObject.quote(v)
    }
    private val auth = mapOf("Authorization" to "Bearer ${token.trim()}")
    private val drive get() = s.driveId.trim().also { if (it.isEmpty() || !it.all(Char::isDigit)) throw CloudException(Reason.BAD_CONFIG) }

    /** Appel JSON : erreur HTTP ou {"result":"error"} → CloudException ; renvoie « data ». */
    private fun call(method: String, url: String, body: String? = null, file: File? = null, off: Long = 0, len: Long = 0,
                     progress: ((Long) -> Unit)? = null): Any? {
        val h = auth + ("Content-Type" to if (file != null) "application/octet-stream" else "application/json")
        val r = Http.call(method, url, h, body?.toByteArray() ?: if (file == null && method == "POST") ByteArray(0) else null,
            file, off, len, progress)
        val o = runCatching { org.json.JSONObject(r.body) }.getOrNull()
        val err = o?.optJSONObject("error")
        if (r.code !in 200..299 || o?.optString("result") == "error") {
            val code = err?.optString("code").orEmpty()
            val desc = listOf(code, err?.optString("description").orEmpty()).filter { it.isNotEmpty() }.joinToString(" : ").ifEmpty { null }
            throw when {
                r.code == 401 -> CloudException(Reason.AUTH, 401, desc)
                r.code == 403 -> CloudException(Reason.DENIED, 403, desc)
                r.code == 404 || code.contains("not_found") || code.contains("session") -> CloudException(Reason.NOT_FOUND, r.code, desc)
                else -> CloudException(Reason.HTTP, r.code, desc)
            }
        }
        return o?.opt("data")
    }

    private fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
    private fun dirOf(key: String) = key.substringBeforeLast('/', "").trim('/')

    override fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit) {
        val len = file.length()
        if (len > size) { putChunk(file, key, 1, 0, len, resume, progress); return }
        // petit fichier : envoi en une requête (recommandé par Infomaniak sous 100 Mo)
        val q = listOfNotNull("directory_id=$ROOT", dirOf(key).takeIf { it.isNotEmpty() }?.let { "directory_path=${enc(it)}" },
            "file_name=${enc(key.substringAfterLast('/'))}", "total_size=$len", "conflict=version").joinToString("&")
        resume.fileId = fileId(call("POST", "$api/3/drive/$drive/upload?$q", file = file, len = len, progress = progress))
    }

    /** Réponse de /upload (data = fichier) ou de /finish (data.file) → id du fichier. */
    private fun fileId(d: Any?): String? = (d as? org.json.JSONObject)?.let { o ->
        (o.optJSONObject("file") ?: o).optLong("id", 0).takeIf { it > 0 }?.toString()
    }

    /** Un appel = un morceau de DIRECT_CHUNK (ou le fichier entier), découpé en morceaux kDrive numérotés globalement. */
    override fun putChunk(chunk: File, key: String, part: Int, offset: Long, total: Long, resume: Resume, progress: (Long) -> Unit) {
        val len = chunk.length()
        if (part == 1 || resume.uploadId == null) {
            if (part != 1) throw CloudException(Reason.NOT_FOUND)
            resume.uploadId?.let { abort(key, resume) }
            val body = buildString {
                append("{\"conflict\":\"version\",\"directory_id\":$ROOT,")
                dirOf(key).takeIf { it.isNotEmpty() }?.let { append("\"directory_path\":${json(it)},") }
                append("\"file_name\":${json(key.substringAfterLast('/'))},\"total_size\":$total,")
                append("\"total_chunks\":${maxOf(1, chunkCount(total, size))}}")
            }
            val d = call("POST", "$api/3/drive/$drive/upload/session/start", body) as? org.json.JSONObject
                ?: throw CloudException(Reason.BAD_RESPONSE)
            resume.uploadId = d.getString("token") + "\n" + d.optString("upload_url").ifEmpty { api }.trimEnd('/')
            resume.started = true
        }
        val (token, host) = resume.uploadId!!.split("\n").let { it[0] to it.getOrElse(1) { api } }
        var sent = 0L
        while (sent < len || (len == 0L && sent == 0L)) {
            val n = minOf(size, len - sent)
            val number = (offset + sent) / size + 1
            val base = sent
            call("POST", "$host/3/drive/$drive/upload/session/$token/chunk?chunk_number=$number&chunk_size=$n",
                file = chunk, off = sent, len = n) { progress(base + it) }
            sent += n
            if (len == 0L) break
        }
        if (offset + len >= total) {
            resume.fileId = fileId(call("POST", "$api/3/drive/$drive/upload/session/$token/finish", "{}"))
            resume.uploadId = null
        }
    }

    override fun abort(key: String, resume: Resume) {
        val token = resume.uploadId?.substringBefore("\n") ?: return
        runCatching { call("DELETE", "$api/2/drive/$drive/upload/session/$token") }
        resume.uploadId = null
    }

    /** Identifiant du fichier/dossier [path] (relatif à la racine), null s'il n'existe pas. */
    private fun idOf(path: String): Long? {
        var id = ROOT
        for (name in path.trim('/').split('/').filter { it.isNotEmpty() }) {
            val d = try { call("GET", "$api/3/drive/$drive/files/$id/name?name=${enc(name)}") }
                    catch (e: CloudException) { if (e.reason == Reason.NOT_FOUND) return null else throw e }
            id = (d as? org.json.JSONObject)?.optLong("id", -1)?.takeIf { it > 0 } ?: return null
        }
        return id
    }

    override fun delete(key: String) {
        val id = idOf(key) ?: return
        call("DELETE", "$api/2/drive/$drive/files/$id")   // vers la corbeille kDrive
    }

    /** Pas d'appel réseau ici (appelé depuis l'UI) : lien vers le drive ; vers le fichier avec son id gardé à la fin de l'envoi. */
    override fun link(key: String) = "https://ksuite.infomaniak.com/kdrive/app/drive/$drive"
    fun link(key: String, fileId: String?) = fileId?.let { "${link(key)}/redirect/$it" } ?: link(key)

    // ponytail: 1000 premiers éléments du dossier, paginer (cursor) si besoin
    override fun dirs(folder: String): List<String> {
        val id = idOf(folder) ?: throw CloudException(Reason.NOT_FOUND)
        val arr = call("GET", "$api/3/drive/$drive/files/$id/files?limit=1000") as? org.json.JSONArray ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optString("type") == "dir" }
            .map { it.optString("name") }.filter { it.isNotEmpty() }.sorted()
    }
}
