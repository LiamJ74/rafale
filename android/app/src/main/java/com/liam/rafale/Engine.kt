package com.liam.rafale

import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

const val DEFAULT_UA =
    "Mozilla/5.0 (Linux; Android 16; SM-F966B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36"

class HttpError(val code: Int) : IOException("HTTP $code")

/**
 * Téléchargement segmenté d'une tâche : sonde Range, découpe en N morceaux,
 * un worker par morceau, et quand un worker finit il « vole » la moitié du plus gros morceau restant.
 */
class Engine(private val task: Task, private val onChange: () -> Unit) {
    private val minSplit = 1L shl 20          // pas de morceau < 1 Mo
    private val bytesSinceTick = java.util.concurrent.atomic.AtomicLong()
    /** Position dans le fichier local de l'octet 0 du morceau en cours (mode morceaux), 0 sinon. */
    private var shift = 0L

    suspend fun run() = coroutineScope {
        task.status = Status.ACTIVE
        task.error = null
        task.lastByteAt = 0
        onChange()
        val file = File(task.partPath)
        file.parentFile?.mkdirs()
        val target = Cloud.storage(task.dest)
        if (task.directKey == null) {
            // fichier partiel supprimé entre-temps : la progression enregistrée ne vaut plus rien
            if (!file.exists()) synchronized(task.segments) { task.segments.clear() }
            if (task.total < 0 || task.segments.isEmpty()) {
                probe()
                // destination stockage + Range + taille connue : morceaux téléchargés, envoyés puis effacés un par un
                if (target != null && task.resumable && task.total > 0 && Cloud.chunkable(target)) {
                    task.directKey = target.key(task.name)
                    task.directResume.method = Cloud.storage(target.id)?.chunkMethod?.ifEmpty { null }
                }
            }
        }
        val ticker = launch {
            while (isActive) {
                delay(1000)
                task.speed = bytesSinceTick.getAndSet(0)
                onChange()
            }
        }
        try {
            if (task.directKey != null) {
                chunked(target ?: throw IOException(Downloads.app.getString(R.string.cloud_err_storage_gone)), file)
                task.status = Status.DONE
                task.finishedAt = System.currentTimeMillis()
                onChange()
                return@coroutineScope
            }
            if (!task.resumable) {
                // pas de Range : on repart de zéro, un seul flux
                file.delete()
                synchronized(task.segments) { task.segments.clear(); task.segments.add(Segment(0, Long.MAX_VALUE, 0)) }
            } else {
                // copie complète vers un stockage : tout le fichier doit tenir dans le tampon
                if (target != null) needSpace(file, synchronized(task.segments) {
                    if (task.segments.isEmpty()) task.total else task.segments.sumOf { it.remaining }
                })
                RandomAccessFile(file, "rw").use { if (it.length() != task.total) it.setLength(task.total) }
                if (task.segments.isEmpty()) split(0, task.total - 1)
            }
            fetch(file)
        } finally {
            ticker.cancel()
            task.speed = 0
            task.activeConnections = 0
        }
        // fin : renommer le .rafale vers le nom final
        val dest = uniqueFile(File(task.path))
        if (!file.renameTo(dest)) throw IOException(Downloads.app.getString(R.string.err_rename))
        task.name = dest.name
        if (!task.resumable) task.total = dest.length()
        task.status = Status.DONE
        task.finishedAt = System.currentTimeMillis()
        onChange()
    }

    private fun open(from: Long, to: Long?): HttpURLConnection {
        var url = URL(task.url)
        repeat(6) {
            val c = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", task.userAgent ?: DEFAULT_UA)
                setRequestProperty("Accept-Encoding", "identity")
                task.referrer?.let { setRequestProperty("Referer", it) }
                task.cookies?.let { setRequestProperty("Cookie", it) }
                if (to != null || from > 0) setRequestProperty("Range", "bytes=$from-${to ?: ""}")
            }
            val code = c.responseCode
            if (code in 300..399) {
                url = URL(url, c.getHeaderField("Location")); c.disconnect(); return@repeat
            }
            if (code >= 400) { c.disconnect(); throw HttpError(code) }
            return c
        }
        throw IOException(Downloads.app.getString(R.string.err_redirects))
    }

    /** Taille, support des Range et nom de fichier. */
    private fun probe() {
        val c = open(0, 0)
        try {
            val range = c.getHeaderField("Content-Range")            // bytes 0-0/12345
            val totalFromRange = range?.substringAfter('/')?.toLongOrNull()
            task.resumable = c.responseCode == 206 && totalFromRange != null
            task.total = totalFromRange ?: c.contentLengthLong
            c.getHeaderField("Content-Disposition")?.let(::filenameFrom)?.let { if (task.name.isBlank() || task.name == "download") task.name = it }
        } finally { c.disconnect() }
        if (task.name.isBlank()) task.name = "download"
    }

    /** Découpe [from, to] (inclus) en un morceau par connexion. */
    private fun split(from: Long, to: Long) = synchronized(task.segments) {
        val n = task.connections.coerceAtLeast(1).toLong()
        val size = maxOf(minSplit, (to - from + n) / n)
        var s = from
        while (s <= to) {
            val e = minOf(to, s + size - 1)
            task.segments.add(Segment(s, e, s)); s = e + 1
        }
    }

    /** Un worker par segment restant (plus le vol de travail), jusqu'à ce que tout soit reçu. */
    private suspend fun fetch(file: File) = coroutineScope {
        synchronized(task.segments) { task.segments.filter { it.remaining > 0 }.toList() }
            .map { seg -> launch(Dispatchers.IO) { worker(seg, file) } }.joinAll()
    }

    /** Télécharge [from, to] (inclus) dans [file] (octet [from] en position 0) ; reprend les segments déjà entamés. */
    internal suspend fun fetchRange(from: Long, to: Long, file: File, need: (Long) -> Unit = { needSpace(file, it) }) {
        synchronized(task.segments) {
            val cur = task.segments.filter { it.start >= from }
            if (!file.exists() || cur.isEmpty()) { task.segments.removeAll(cur); split(from, to) }
        }
        need(synchronized(task.segments) { task.segments.filter { it.start >= from }.sumOf { it.remaining } })
        RandomAccessFile(file, "rw").use { if (it.length() != to - from + 1) it.setLength(to - from + 1) }
        shift = from
        fetch(file)
    }

    /**
     * Mode morceaux : pour chaque morceau de DIRECT_CHUNK à partir du premier non confirmé, téléchargement (Range,
     * connexions segmentées), envoi au stockage, effacement local. État persisté dans la tâche (reprise).
     */
    private suspend fun chunked(s: Storage, file: File) {
        val r = task.directResume
        val key = task.directKey!!
        val b = Cloud.backendFor(s)
        val job = currentCoroutineContext()[Job]!!
        var reset = false
        while (r.offset < task.total) {
            val a = r.offset
            val (part, e) = chunkAt(a, task.total)
            fetchRange(a, e, file)
            var attempt = 0
            var restart = false
            while (true) {
                try {
                    b.putChunk(file, key, part, a, task.total, r) { if (!job.isActive) throw CancellationException() }
                    break
                } catch (x: CancellationException) {
                    throw x
                } catch (x: Exception) {
                    if (!job.isActive) throw CancellationException()
                    // état distant perdu (multipart expiré, fichier partiel effacé) : on recommence tout, une fois
                    if (x is CloudException && x.reason == Reason.NOT_FOUND && a > 0 && !reset) {
                        reset = true; restart = true
                        r.offset = 0; r.uploadId = null; r.etags.clear(); r.started = false
                        synchronized(task.segments) { task.segments.clear() }
                        file.delete()
                        break
                    }
                    if (!Cloud.transient(x, s.kind) || ++attempt > 3) throw IOException(Cloud.human(x), x)
                    delay(5_000L * (1 shl (2 * (attempt - 1))))     // 5 s, 20 s, 80 s
                }
            }
            if (restart) continue
            // morceau confirmé : les précédents se résument à un seul segment terminé
            synchronized(task.segments) { task.segments.clear(); task.segments.add(Segment(0, e, e + 1)) }
            r.offset = e + 1
            Downloads.save()
            file.delete()
            onChange()
        }
    }

    /** Échec immédiat si le tampon local ne peut pas recevoir [bytes]. */
    private fun needSpace(file: File, bytes: Long) {
        val free = android.os.StatFs(file.parentFile!!.path).availableBytes
        if (free < bytes) throw IOException(Downloads.app.getString(R.string.err_space_need,
            android.text.format.Formatter.formatShortFileSize(Downloads.app, bytes),
            android.text.format.Formatter.formatShortFileSize(Downloads.app, free)))
    }

    /** Prend la moitié restante du plus gros morceau en cours. */
    private fun steal(): Segment? = synchronized(task.segments) {
        val big = task.segments.maxByOrNull { it.remaining } ?: return null
        if (big.remaining < 2 * minSplit) return null
        val mid = big.pos + big.remaining / 2
        val seg = Segment(mid, big.end, mid)
        big.end = mid - 1
        task.segments.add(seg)
        seg
    }

    private suspend fun worker(first: Segment, file: File) {
        var seg: Segment? = first
        synchronized(this) { task.activeConnections++ }
        try {
            while (seg != null) {
                download(seg, file)
                seg = if (task.resumable) steal() else null
            }
        } finally { synchronized(this) { task.activeConnections-- } }
    }

    private suspend fun download(seg: Segment, file: File) {
        var attempt = 0
        while (seg.remaining > 0) {
            currentCoroutineContext().ensureActive()
            try {
                val c = if (task.resumable) open(seg.pos, seg.end) else open(0, null)
                try {
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(seg.pos - shift)
                        val buf = ByteArray(64 * 1024)
                        c.inputStream.use { inp ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val max = if (task.resumable) minOf(buf.size.toLong(), seg.remaining).toInt() else buf.size
                                if (max <= 0) break
                                val n = inp.read(buf, 0, max)
                                if (n < 0) break
                                raf.write(buf, 0, n)
                                seg.pos += n
                                task.lastByteAt = System.currentTimeMillis()
                                bytesSinceTick.addAndGet(n.toLong())
                                RateLimiter.acquire(n)
                            }
                        }
                    }
                } finally { c.disconnect() }
                if (!task.resumable) { seg.end = seg.pos - 1; return }
                attempt = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpError) {
                if (e.code in 400..499 && e.code != 408 && e.code != 429) throw e
                if (++attempt > 5) throw e
                delay(2000L * attempt)
            } catch (e: IOException) {
                if (!task.resumable || ++attempt > 5) throw e
                delay(2000L * attempt)
            }
        }
    }

    private fun filenameFrom(cd: String): String? {
        Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(cd)?.let {
            return URLDecoder.decode(it.groupValues[1], "UTF-8")
        }
        return Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
    }

    private fun uniqueFile(f: File): File {
        if (!f.exists()) return f
        val base = f.nameWithoutExtension
        val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
        var i = 1
        while (true) { val c = File(f.parentFile, "$base ($i)$ext"); if (!c.exists()) return c; i++ }
    }
}

/** Limite de vitesse globale (seau à jetons), 0 = illimité. */
object RateLimiter {
    @Volatile var bytesPerSec: Long = 0
    private var available = 0L
    private var last = System.nanoTime()

    suspend fun acquire(n: Int) {
        val limit = bytesPerSec
        if (limit <= 0) return
        while (true) {
            val wait: Long
            synchronized(this) {
                val now = System.nanoTime()
                available = minOf(limit, available + (now - last) * limit / 1_000_000_000)
                last = now
                if (available >= n) { available -= n; return }
                wait = ((n - available) * 1000 / limit).coerceAtLeast(5)
            }
            delay(wait)
        }
    }
}
