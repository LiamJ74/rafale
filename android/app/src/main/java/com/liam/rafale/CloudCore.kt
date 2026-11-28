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
    S3("S3", 443), WEBDAV("WebDAV", 443), FTP("FTP", 21), SFTP("SFTP", 22), SCP("SCP", 22);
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
) {
    val displayName: String get() = name.ifBlank {
        when (kind) {
            Kind.S3 -> bucket
            Kind.WEBDAV -> runCatching { URI(url.trim()).host }.getOrNull() ?: url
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

enum class Reason { AUTH, DENIED, NOT_FOUND, HTTP, BAD_CONFIG, BAD_RESPONSE, HOST_KEY_CHANGED }

/** Erreur de stockage ; le texte affiché est localisé côté Android à partir de [reason]. */
class CloudException(val reason: Reason, val code: Int = 0, val detail: String? = null) :
    IOException(listOfNotNull(reason.name, code.takeIf { it != 0 }?.toString(), detail).joinToString(" "))

/** État de reprise d'un envoi, persisté avec lui. */
class Resume(
    var uploadId: String? = null,                    // S3 multipart en cours
    val etags: MutableList<String> = mutableListOf(), // parties S3 déjà envoyées
    var started: Boolean = false,                    // FTP/SFTP : un essai a déjà écrit côté serveur
)

interface Backend {
    /** Envoie [file] vers [key]. [progress] reçoit le total envoyé ; une exception levée dedans interrompt l'envoi. */
    fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit)
    fun delete(key: String)
    fun link(key: String): String
    /** Abandonne un envoi resté à moitié (parties S3 facturées). */
    fun abort(key: String, resume: Resume) {}
}

fun backend(s: Storage, secret: String, onHostKey: (String) -> Unit = {}): Backend = when (s.kind) {
    Kind.S3 -> S3Backend(s, secret)
    Kind.WEBDAV -> WebDavBackend(s, secret)
    Kind.FTP -> FtpBackend(s, secret)
    Kind.SFTP, Kind.SCP -> SshBackend(s, secret, onHostKey)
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
     * Méthode que HttpURLConnection refuse (MKCOL) : requête minimale sans corps sur une socket, renvoie le code.
     * ponytail: pas de proxy ni de redirection, suffisant pour créer un dossier.
     */
    fun rawStatus(method: String, url: String, headers: Map<String, String>): Int {
        val u = URI(url)
        val https = u.scheme == "https"
        val port = if (u.port != -1) u.port else if (https) 443 else 80
        val sock: Socket = if (https) (SSLSocketFactory.getDefault().createSocket(u.host, port) as SSLSocket).apply {
            sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            startHandshake()
        } else Socket(u.host, port)
        sock.use { s ->
            s.soTimeout = 30_000
            val host = if (u.port == -1) u.host else "${u.host}:${u.port}"
            val req = buildString {
                append("$method ${u.rawPath} HTTP/1.1\r\nHost: $host\r\nContent-Length: 0\r\nConnection: close\r\n")
                headers.forEach { (k, v) -> append("$k: $v\r\n") }
                append("\r\n")
            }
            s.getOutputStream().apply { write(req.toByteArray()); flush() }
            val line = s.getInputStream().bufferedReader().readLine() ?: throw EOFException()
            return line.split(" ").getOrNull(1)?.toIntOrNull() ?: throw CloudException(Reason.BAD_RESPONSE, detail = line)
        }
    }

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
        val id = resume.uploadId ?: run {
            val r = req("POST", url(key, listOf("uploads" to "")), body = ByteArray(0))
            (Http.tag("UploadId", r.body) ?: throw CloudException(Reason.BAD_RESPONSE)).also {
                resume.uploadId = it; resume.etags.clear()
            }
        }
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
            val xml = "<CompleteMultipartUpload>" + resume.etags.mapIndexed { i, e ->
                "<Part><PartNumber>${i + 1}</PartNumber><ETag>$e</ETag></Part>"
            }.joinToString("") + "</CompleteMultipartUpload>"
            val r = req("POST", url(key, listOf("uploadId" to id)), body = xml.toByteArray())
            // S3 peut répondre 200 avec une erreur dans le corps
            if (Http.tag("Code", r.body) != null) throw Http.error(500, r.body)
        } catch (e: CloudException) {
            // envoi inconnu du serveur (expiré, annulé) : le prochain essai repart de zéro
            if (e.reason == Reason.NOT_FOUND) { resume.uploadId = null; resume.etags.clear() }
            throw e
        }
        resume.uploadId = null; resume.etags.clear()
    }

    override fun abort(key: String, resume: Resume) {
        val id = resume.uploadId ?: return
        runCatching { req("DELETE", url(key, listOf("uploadId" to id))) }
        resume.uploadId = null; resume.etags.clear()
    }

    override fun delete(key: String) { req("DELETE", url(key)) }
    override fun link(key: String) = signer.presign(url(key))
}

// MARK: - WebDAV

class WebDavBackend(private val s: Storage, secret: String) : Backend {
    private val auth = mapOf("Authorization" to "Basic " + Base64.getEncoder().encodeToString("${s.user}:$secret".toByteArray()))

    fun url(key: String): String {
        val base = s.url.trim().trimEnd('/')
        if (runCatching { URI(base).host }.getOrNull().isNullOrEmpty()) throw CloudException(Reason.BAD_CONFIG)
        return base + "/" + SigV4.encodePath(key)
    }

    override fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit) {
        // dossiers manquants un par un (405 = existe déjà ; le PUT dira s'il y a vraiment un souci)
        val dirs = key.split("/").dropLast(1).filter { it.isNotEmpty() }
        for (i in dirs.indices) runCatching { Http.rawStatus("MKCOL", url(dirs.take(i + 1).joinToString("/") + "/"), auth) }
        val r = Http.call("PUT", url(key), auth, file = file, length = file.length(), progress = progress)
        if (r.code !in 200..299) throw Http.error(r.code, r.body)
    }

    override fun delete(key: String) {
        val r = Http.call("DELETE", url(key), auth)
        if (r.code !in 200..299 && r.code != 404) throw Http.error(r.code, r.body)
    }

    /** Lien direct (il faut les identifiants WebDAV pour l'ouvrir). */
    override fun link(key: String) = url(key)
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

    override fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit): Unit = session { c ->
        val dir = key.substringBeforeLast('/', "")
        if (dir.isNotEmpty()) {
            val parts = dir.split("/")
            for (i in parts.indices) parts.take(i + 1).joinToString("/").takeIf { it.isNotEmpty() }?.let { c.makeDirectory(it) }
        }
        // reprise : seulement si un essai précédent a déjà écrit ce fichier (sinon on écrase)
        val size = file.length()
        val off = if (resume.started) runCatching { c.getSize(key)?.trim()?.toLong() }.getOrNull()?.takeIf { it in 1..size } ?: 0L else 0L
        if (off == size && size > 0) { progress(size); return@session }
        if (off > 0) c.restartOffset = off
        val out = c.storeFileStream(key) ?: throw CloudException(Reason.HTTP, c.replyCode, c.replyString?.trim())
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

    override fun upload(file: File, key: String, resume: Resume, progress: (Long) -> Unit): Unit = session { ss ->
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
                var err: Exception? = null
                val mon = object : SftpProgressMonitor {
                    var total = 0L
                    override fun init(op: Int, src: String?, dest: String?, max: Long) {}
                    override fun count(n: Long) = try { total += n; progress(total); true } catch (e: Exception) { err = e; false }
                    override fun end() {}
                }
                val mode = if (resume.started) ChannelSftp.RESUME else ChannelSftp.OVERWRITE
                resume.started = true
                try { ch.put(file.path, key, mon, mode) } catch (e: SftpException) {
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

    override fun link(key: String): String {
        val p = if (s.port > 0 && s.port != 22) ":${s.port}" else ""
        val path = if (key.startsWith("/")) SigV4.encodePath(key) else "/~/" + SigV4.encodePath(key)
        return "${if (s.kind == Kind.SCP) "scp" else "sftp"}://${SigV4.encode(s.user.trim())}@${s.host.trim()}$p$path"
    }
}
