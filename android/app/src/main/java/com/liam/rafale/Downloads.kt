package com.liam.rafale

import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.util.UUID

/** Snapshot immuable pour l'UI. */
data class Item(
    val id: String, val name: String, val url: String, val path: String,
    val status: Status, val total: Long, val done: Long, val speed: Long,
    val connections: Int, val error: String?, val resumable: Boolean, val date: Long,
    val isTorrent: Boolean = false, val seeds: Int = 0, val stalled: Boolean = false,
    val upSpeed: Long = 0, val uploaded: Long = 0, val sequential: Boolean = false,
    val dest: String? = null, val sha256: String? = null,
    val chunk: Int = 0, val chunks: Int = 0,   // envoi direct par morceaux : morceau en cours / nombre (0 = copie complète)
) {
    val ratio get() = if (total > 0) uploaded.toFloat() / total else 0f
    val progress get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    val eta get() = if (speed > 0 && total > done) (total - done) / speed else null
    val category get() = Category.of(name)
}

data class Settings(
    val maxConcurrent: Int = 3,
    val connections: Int = 8,
    val speedLimitKBs: Int = 0,
    val organize: Boolean = false,
    // torrents
    val seedRatio: Float = 0f,          // 0 = ne pas partager après la fin
    val seedMinutes: Int = 0,           // 0 = pas de limite de durée (si ratio > 0)
    val uploadLimitKBs: Int = 0,
    val listenPort: Int = 0,            // 0 = aléatoire
    val dht: Boolean = true,
    val lsd: Boolean = true,
    val utp: Boolean = true,
    val encryption: Int = 1,            // 0 forcé, 1 préféré, 2 désactivé
    val maxPeers: Int = 200,
    val extraTrackers: Boolean = true,
    val sequentialDefault: Boolean = false,
    // suppression d'un téléchargement : demander, sinon appliquer le choix mémorisé
    val deleteAsk: Boolean = true,
    val deleteFiles: Boolean = false,
    // apparence : id d'un thème de docs/themes.json, ou « auto » (suit le mode sombre du système)
    val theme: String = "auto",
    // captures (navigateur, partage, magnet, .torrent) : fenêtre de confirmation, sinon départ direct
    val askBeforeDownload: Boolean = true,
    // dossier local par défaut ("" = Téléchargements/Rafale) et 3 derniers dossiers choisis
    val downloadDir: String = "",
    val recentDirs: List<String> = emptyList(),
    // réseau et batterie : pause automatique (reprise seule) sur réseau facturé / sous [batteryMin] % hors charge (0 = jamais)
    val wifiOnly: Boolean = false,
    val batteryMin: Int = 0,
    // planificateur : plages horaires avec leur limite ; hors plage, speedLimitKBs
    val slots: List<Slot> = emptyList(),
    val offPeakOnly: Boolean = false,
    // fin d'un téléchargement local : SHA-256, extraction des archives
    val hashOnDone: Boolean = true,
    val autoExtract: Boolean = false,
    val extractDelete: Boolean = false,
    val siteRules: List<SiteRule> = emptyList(),
) {
    fun toJson() = JSONObject().put("maxConcurrent", maxConcurrent).put("connections", connections)
        .put("speedLimitKBs", speedLimitKBs).put("organize", organize)
        .put("seedRatio", seedRatio.toDouble()).put("seedMinutes", seedMinutes).put("uploadLimitKBs", uploadLimitKBs)
        .put("listenPort", listenPort).put("dht", dht).put("lsd", lsd).put("utp", utp).put("encryption", encryption)
        .put("maxPeers", maxPeers).put("extraTrackers", extraTrackers).put("sequentialDefault", sequentialDefault)
        .put("deleteAsk", deleteAsk).put("deleteFiles", deleteFiles).put("theme", theme)
        .put("askBeforeDownload", askBeforeDownload).put("downloadDir", downloadDir).put("recentDirs", JSONArray(recentDirs))
        .put("wifiOnly", wifiOnly).put("batteryMin", batteryMin).put("slots", slots.jsonArray { it.toJson() })
        .put("offPeakOnly", offPeakOnly).put("hashOnDone", hashOnDone).put("autoExtract", autoExtract)
        .put("extractDelete", extractDelete).put("siteRules", siteRules.jsonArray { it.toJson() })
    companion object {
        fun from(o: JSONObject) = Settings(o.optInt("maxConcurrent", 3), o.optInt("connections", 8),
            o.optInt("speedLimitKBs", 0), o.optBoolean("organize", false),
            o.optDouble("seedRatio", 0.0).toFloat(), o.optInt("seedMinutes", 0), o.optInt("uploadLimitKBs", 0),
            o.optInt("listenPort", 0), o.optBoolean("dht", true), o.optBoolean("lsd", true), o.optBoolean("utp", true),
            o.optInt("encryption", 1), o.optInt("maxPeers", 200), o.optBoolean("extraTrackers", true),
            o.optBoolean("sequentialDefault", false), o.optBoolean("deleteAsk", true), o.optBoolean("deleteFiles", false),
            o.optString("theme", "auto"), o.optBoolean("askBeforeDownload", true), o.optString("downloadDir"),
            o.optJSONArray("recentDirs")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
            o.optBoolean("wifiOnly"), o.optInt("batteryMin"), o.optJSONArray("slots").objects(Slot::from),
            o.optBoolean("offPeakOnly"), o.optBoolean("hashOnDone", true), o.optBoolean("autoExtract"),
            o.optBoolean("extractDelete"), o.optJSONArray("siteRules").objects(SiteRule::from))
    }
}

/** Gestionnaire unique (process de l'app) : file d'attente, persistance, état observable. */
/** Nom d'un Content-Disposition (filename*=UTF-8'' prioritaire). */
fun filenameFrom(cd: String): String? {
    Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(cd)?.let {
        return java.net.URLDecoder.decode(it.groupValues[1], "UTF-8")
    }
    return Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
}

/** Nom d'après l'URL : paramètre response-content-disposition (GitHub, S3 signés…) sinon dernier segment. */
fun nameFromUrl(url: String): String = runCatching {
    Regex("[?&]response-content-disposition=([^&]+)", RegexOption.IGNORE_CASE).find(url)
        ?.let { filenameFrom(java.net.URLDecoder.decode(it.groupValues[1], "UTF-8")) }
        ?: urlSegment(url)
}.getOrDefault("")

fun urlSegment(url: String): String =
    runCatching { java.net.URLDecoder.decode(url.substringBefore('?').substringAfterLast('/'), "UTF-8") }.getOrDefault("")

object Downloads {
    /** Contexte de l'app (chaînes localisées hors Compose). */
    lateinit var app: Context
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tasks = mutableListOf<Task>()
    private val jobs = mutableMapOf<String, Job>()

    private val _items = MutableStateFlow<List<Item>>(emptyList())
    val items: StateFlow<List<Item>> = _items
    private val _speedHistory = MutableStateFlow(List(60) { 0L })
    val speedHistory: StateFlow<List<Long>> = _speedHistory
    private val _history = MutableStateFlow<List<Finished>>(emptyList())
    /** Téléchargements terminés (pour les statistiques), indépendant de la liste qu'on peut vider. */
    val history: StateFlow<List<Finished>> = _history
    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings

    /** Dossier par défaut choisi dans les réglages, sinon Téléchargements/Rafale. */
    val baseDir: String
        get() = _settings.value.downloadDir.ifBlank {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Rafale").path
        }

    private val stateFile get() = File(app.filesDir, "downloads.json")
    private val settingsFile get() = File(app.filesDir, "settings.json")
    private val historyFile get() = File(app.filesDir, "history.json")

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        runCatching { _settings.value = Settings.from(JSONObject(settingsFile.readText())) }
        runCatching {
            val a = JSONArray(stateFile.readText())
            for (i in 0 until a.length()) tasks.add(Task.from(a.getJSONObject(i)))
        }
        loadHistory()
        Cloud.init(app)
        watch()
        applyRules()
        publish()
        scope.launch {
            var minute = minuteNow()
            while (isActive) {
                delay(1000)
                // planificateur : changement de plage à la minute près
                if (minuteNow() != minute) { minute = minuteNow(); applyRules() }
                val total = synchronized(tasks) { tasks.sumOf { it.speed } }
                _speedHistory.value = (_speedHistory.value + total).takeLast(60)
                publish()
            }
        }
        scope.launch { while (isActive) { delay(3000); save() } }
    }

    // MARK: actions

    /** Renvoie l'id du téléchargement créé, null si refusé ou déjà en cours. */
    fun add(url: String, name: String?, referrer: String? = null, cookies: String? = null,
            userAgent: String? = null, paused: Boolean = false, connections: Int? = null, dest: String? = null,
            dir: String? = null, folder: String? = null): String? {
        val clean = url.trim()
        if (clean.startsWith("magnet:") || (clean.startsWith("/") && clean.endsWith(".torrent"))) {
            return addTorrent(clean, name, paused, dest, dir, folder)
        }
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) return null
        synchronized(tasks) {
            // idempotence : même URL déjà en cours
            if (tasks.any { it.url == clean && it.status in setOf(Status.QUEUED, Status.ACTIVE, Status.PAUSED) }) return null
        }
        val guessed = name?.takeIf { it.isNotBlank() && it != urlSegment(clean) } ?: nameFromUrl(clean)
        val t = Task(UUID.randomUUID().toString(), clean, guessed.ifBlank { "download" }, dirFor(dest, dir),
            referrer, cookies, userAgent, connections ?: _settings.value.connections, dest = dest, folder = folder?.let(::cleanFolder))
        t.status = if (paused) Status.PAUSED else Status.QUEUED
        synchronized(tasks) { tasks.add(0, t) }
        if (bulk) return t.id
        ensureService()
        schedule()
        return t.id
    }

    @Volatile private var bulk = false

    /** Ajout en masse : une seule mise à jour de la file à la fin. */
    fun addMany(urls: List<String>, paused: Boolean, dest: String?) {
        synchronized(this) {
            bulk = true
            try { urls.forEach { add(it, null, paused = paused, dest = dest) } } finally { bulk = false }
        }
        ensureService(); schedule()
    }

    /** Tuile / widget : tout mettre en pause s'il y a quelque chose en cours, sinon tout reprendre. */
    fun toggleAll() = if (synchronized(tasks) { tasks.any { it.status == Status.ACTIVE || it.status == Status.QUEUED } }) pauseAll() else resumeAll()

    /** Lien magnet ou chemin d'un fichier .torrent local. */
    fun addTorrent(source: String, name: String? = null, paused: Boolean = false, dest: String? = null,
                   dir: String? = null, folder: String? = null): String? {
        synchronized(tasks) {
            if (tasks.any { it.url == source && it.status != Status.DONE }) return null
        }
        val dn = if (source.startsWith("magnet:"))
            Regex("[?&]dn=([^&]+)").find(source)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        else null
        val t = Task(UUID.randomUUID().toString(), source, name?.takeIf { it.isNotBlank() } ?: dn ?: "",
            dirFor(dest, dir), kind = "torrent", dest = dest, folder = folder?.let(::cleanFolder)).also { it.sequential = _settings.value.sequentialDefault }
        t.status = if (paused) Status.PAUSED else Status.QUEUED
        synchronized(tasks) { tasks.add(0, t) }
        ensureService()
        schedule()
        return t.id
    }

    /** Destination « stockage » : téléchargement dans le tampon privé de l'app, envoyé puis supprimé ; sinon [dir] ou le dossier par défaut. */
    private fun dirFor(dest: String?, dir: String? = null) =
        if (dest != null && Cloud.storage(dest) != null) Cloud.bufferDir.path else dir ?: baseDir

    /** Le dossier existe (ou se crée) et l'app peut y créer un fichier. */
    fun writable(path: String): Boolean = runCatching {
        val d = File(path).apply { mkdirs() }
        File(d, ".rafale-${System.nanoTime()}").let { it.createNewFile().also { _ -> it.delete() } }
    }.getOrDefault(false)

    /** Mémorise un dossier choisi (3 derniers, le plus récent d'abord). */
    fun rememberDir(path: String) {
        val s = _settings.value
        updateSettings(s.copy(recentDirs = (listOf(path) + s.recentDirs.filter { it != path }).take(3)))
    }

    fun pause(id: String) {
        val t = find(id) ?: return
        jobs.remove(id)?.cancel()
        t.status = if (t.status == Status.SEEDING) Status.DONE else Status.PAUSED
        t.speed = 0; t.upSpeed = 0
        schedule()
    }

    fun resume(id: String) {
        val t = find(id) ?: return
        if (t.status == Status.PAUSED || t.status == Status.ERROR) { t.status = Status.QUEUED; t.error = null }
        ensureService(); schedule()
    }

    fun remove(id: String, deleteFile: Boolean) {
        val t = find(id) ?: return
        val job = jobs.remove(id)
        synchronized(tasks) { tasks.remove(t) }
        schedule()
        // envoi direct par morceaux inachevé : abandon côté serveur, et le morceau local ne sert plus à rien
        if (t.directKey != null && t.status != Status.DONE) {
            scope.launch(Dispatchers.IO) { job?.cancelAndJoin(); File(t.partPath).delete(); Cloud.abortDirect(t) }
            return
        }
        if (!deleteFile) { job?.cancel(); return }
        scope.launch(Dispatchers.IO) {
            job?.cancelAndJoin()      // le moteur a fini d'écrire avant qu'on efface
            File(t.partPath).delete()
            val f = File(t.path)
            // garde-fou : jamais le dossier de téléchargement lui-même (torrent sans nom encore)
            if (t.name.isNotBlank() && f.canonicalFile != File(t.dir).canonicalFile) {
                if (f.isDirectory) f.deleteRecursively() else f.delete()
            }
        }
    }

    fun removeAll(deleteFile: Boolean) = synchronized(tasks) { tasks.filter { it.status != Status.DONE }.map { it.id } }.forEach { remove(it, deleteFile) }
    fun pauseAll() = synchronized(tasks) { tasks.filter { it.status == Status.ACTIVE || it.status == Status.QUEUED }.map { it.id } }.forEach(::pause)
    fun resumeAll() = synchronized(tasks) { tasks.filter { it.status == Status.PAUSED }.map { it.id } }.forEach(::resume)
    fun clearDone() { synchronized(tasks) { tasks.removeAll { it.status == Status.DONE } }; schedule() }

    fun updateSettings(s: Settings) {
        _settings.value = s
        runCatching { settingsFile.writeText(s.toJson().toString()) }
        lastLimit = -1
        applyRules()
    }

    // MARK: règles (réseau, batterie, horaires)

    @Volatile private var metered = false
    @Volatile private var battery = 100
    @Volatile private var charging = true
    @Volatile private var lastLimit = -1
    private val _hold = MutableStateFlow<Int?>(null)
    /** Raison (R.string) pour laquelle la file attend, null = rien ne la retient. */
    val hold: StateFlow<Int?> = _hold

    /** Réseau facturé à l'usage et batterie : suivis sans réveil (rappels du système). */
    private fun watch() {
        runCatching {
            app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                    val m = !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
                        !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)
                    if (m != metered) { metered = m; applyRules() }
                }
            })
        }
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val pct = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                if (pct != battery || plugged != charging) { battery = pct; charging = plugged; applyRules() }
            }
        }, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    /** Ce qui arrête tout (téléchargements en cours compris), sinon null. */
    private fun stopReason(s: Settings) = when {
        s.wifiOnly && metered -> R.string.hold_metered
        s.batteryMin > 0 && !charging && battery <= s.batteryMin -> R.string.hold_battery
        else -> null
    }

    private fun effective() = _settings.value.let { it.copy(speedLimitKBs = limitAt(it, minuteNow())) }

    /** Limite de la plage en cours ; réseau / batterie : les téléchargements actifs repassent en file (pas en pause : ils reprendront seuls). */
    private fun applyRules() {
        val s = effective()
        if (s.speedLimitKBs != lastLimit) {
            lastLimit = s.speedLimitKBs
            RateLimiter.bytesPerSec = s.speedLimitKBs * 1024L
            TorrentEngine.apply(s)
        }
        val stop = stopReason(s)
        if (stop != null) synchronized(tasks) { tasks.filter { it.status == Status.ACTIVE } }.forEach { t ->
            t.status = Status.QUEUED; t.speed = 0     // avant l'annulation : runTask ne la transforme pas en pause
            jobs.remove(t.id)?.cancel()
        }
        schedule()
    }

    private fun startHold(s: Settings) = stopReason(s) ?: if (!mayStart(s, minuteNow())) R.string.hold_offpeak else null

    // MARK: file d'attente

    @Synchronized
    private fun schedule() {
        val max = _settings.value.maxConcurrent
        val held = startHold(_settings.value)
        _hold.value = held
        if (held == null) synchronized(tasks) {
            // les torrents en partage n'occupent pas de place dans la file
            var running = jobs.keys.count { id -> tasks.firstOrNull { it.id == id }?.status != Status.SEEDING }
            for (t in tasks.reversed()) {          // plus ancien d'abord
                if (running >= max) break
                if (t.status != Status.QUEUED || jobs.containsKey(t.id)) continue
                running++
                jobs[t.id] = scope.launch(Dispatchers.IO) { runTask(t) }
            }
        }
        publish(); save()
    }

    private suspend fun runTask(t: Task) {
        try {
            // destination stockage : on envoie une fois le partage du torrent terminé (le fichier local est ensuite effacé)
            if (t.isTorrent) {
                TorrentEngine.run(t, effective(), { publish() }, { if (t.dest == null) finished(t) })
                if (t.dest != null) finished(t)
            } else { Engine(t) { publish() }.run(); finished(t) }
            // un .torrent téléchargé depuis le navigateur : on lance le torrent qu'il décrit
            if (!t.isTorrent && t.dest == null && t.name.endsWith(".torrent", true)) addTorrent(t.path)
        } catch (e: CancellationException) {
            if (t.status == Status.ACTIVE) t.status = Status.PAUSED
            if (t.status == Status.SEEDING) t.status = Status.DONE
        } catch (e: Exception) {
            t.status = Status.ERROR
            t.error = human(e)
            Notifier.failed(app, t)
        } finally {
            t.speed = 0
            synchronized(this) { jobs.remove(t.id) }
            schedule()
        }
    }

    private fun finished(t: Task) {
        record(t)
        val s = Cloud.target(t)
        if (s != null) {
            if (t.directKey != null) Cloud.directDone(t, s) else Cloud.enqueue(t.path, t.name, s, deleteLocal = true, taskId = t.id)
            return
        }
        val done = if (_settings.value.organize) organize(t) else t
        MediaScannerConnection.scanFile(app, arrayOf(done.path), null, null)
        Notifier.done(app, done)
        posting.incrementAndGet()
        scope.launch(Dispatchers.IO) { try { post(done.id) } finally { posting.decrementAndGet() } }
    }

    private val posting = java.util.concurrent.atomic.AtomicInteger()

    /** Après un téléchargement local : SHA-256, extraction, puis envoi automatique vers les stockages. Hors du job (la file continue). */
    private fun post(id: String) {
        val s = _settings.value
        val t = find(id) ?: return
        val f = File(t.path)
        if (s.hashOnDone && !t.isTorrent && f.isFile) runCatching { t.sha256 = digest(f) }.onSuccess { publish(); save() }
        if (s.autoExtract && f.isFile && Extract.isArchive(f.name)) {
            if (Extract.multipart(f)) Notifier.extracted(app, t.name, app.getString(R.string.extract_err_multipart))
            else try {
                val out = Extract.run(f)
                if (s.extractDelete && f.delete()) t.name = out.name     // la ligne pointe vers le dossier extrait
                MediaScannerConnection.scanFile(app, out.walkTopDown().filter { it.isFile }.map { it.path }.take(500).toList().toTypedArray(), null, null)
                Notifier.extracted(app, out.name, null, out.path)
            } catch (e: ExtractException) {
                Notifier.extracted(app, t.name, app.getString(e.res, e.arg ?: ""))
            } catch (e: Exception) {
                Notifier.extracted(app, t.name, human(e))
            }
            publish(); save()
        }
        Cloud.downloadFinished(t.path, t.name)
    }

    /** SHA-256 calculé à la demande (menu), mémorisé. */
    fun hashOf(id: String, progress: (Long) -> Unit = {}): String? {
        val t = find(id) ?: return null
        t.sha256?.let { return it }
        return runCatching { digest(File(t.path), progress = progress) }.getOrNull()?.also { t.sha256 = it; publish(); save() }
    }

    /** Range le fichier par type ; renvoie la tâche à jour (le chemin change). */
    private fun organize(t: Task): Task {
        val cat = Category.of(t.name)
        if (cat == Category.OTHER) return t
        val dir = File(t.dir, app.getString(cat.titleRes)).apply { mkdirs() }
        val dest = File(dir, t.name)
        if (!dest.exists() && File(t.path).renameTo(dest)) {
            // Task.dir est immuable : on recrée une tâche équivalente pour garder le bon chemin
            val moved = Task(t.id, t.url, t.name, dir.path, t.referrer, t.cookies, t.userAgent, t.connections, t.createdAt, t.kind).also {
                it.total = t.total; it.status = Status.DONE; it.finishedAt = t.finishedAt
                synchronized(t.segments) { it.segments.addAll(t.segments) }
            }
            synchronized(tasks) { val i = tasks.indexOf(t); if (i >= 0) tasks[i] = moved }
            return moved
        }
        return t
    }

    // MARK: historique (statistiques)

    private fun loadHistory() {
        val h = runCatching {
            val a = JSONArray(historyFile.readText())
            (0 until a.length()).map { Finished.from(a.getJSONObject(it)) }
        }.getOrNull()
        // 1re fois : on part des téléchargements terminés déjà dans la liste
        _history.value = h ?: synchronized(tasks) {
            tasks.filter { it.status == Status.DONE }.map { Finished(it.name, it.total.coerceAtLeast(0), it.finishedAt.takeIf { f -> f > 0 } ?: it.createdAt) }
        }.also { saveHistory(it) }
    }

    private fun record(t: Task) {
        _history.value = (listOf(Finished(t.name, t.total.coerceAtLeast(0), t.finishedAt.takeIf { it > 0 } ?: System.currentTimeMillis())) +
            _history.value).take(5000)
        saveHistory(_history.value)
    }

    private fun saveHistory(h: List<Finished>) = runCatching {
        historyFile.writeText(JSONArray().apply { h.forEach { put(it.toJson()) } }.toString())
    }

    private fun human(e: Exception): String = when (e) {
        is HttpError -> when (e.code) {
            403 -> app.getString(R.string.err_403)
            404 -> app.getString(R.string.err_404)
            429 -> app.getString(R.string.err_429)
            in 500..599 -> app.getString(R.string.err_5xx, e.code)
            else -> app.getString(R.string.err_http, e.code)
        }
        is UnknownHostException -> app.getString(R.string.err_offline)
        is java.net.SocketTimeoutException -> app.getString(R.string.err_timeout)
        is IOException -> if (e.message?.contains("ENOSPC") == true) app.getString(R.string.err_no_space) else (e.message ?: app.getString(R.string.err_network))
        else -> e.message ?: e.javaClass.simpleName
    }

    // MARK: état

    private fun find(id: String) = synchronized(tasks) { tasks.firstOrNull { it.id == id } }

    private fun publish() {
        _items.value = synchronized(tasks) {
            tasks.map {
                Item(it.id, it.name, it.url, it.path, it.status, it.total, it.done, it.speed,
                    it.activeConnections, it.error, it.resumable, if (it.status == Status.DONE) it.finishedAt else it.createdAt,
                    it.isTorrent, it.seeds,
                    // aucun octet reçu depuis 5 s alors que le téléchargement tourne
                    it.status == Status.ACTIVE && System.currentTimeMillis() - it.lastByteAt > 5000,
                    it.upSpeed, it.uploaded, it.sequential, it.dest, it.sha256,
                    if (it.directKey != null) minOf(chunkCount(it.total), chunkAt(it.directResume.offset, it.total).first) else 0,
                    if (it.directKey != null) chunkCount(it.total) else 0)
            }
        }
        Notifier.progress(app, _items.value)
        Widgets.update(app, _items.value)
    }

    @Synchronized
    fun save() {
        val a = JSONArray()
        synchronized(tasks) { tasks.forEach { a.put(it.toJson()) } }
        runCatching {
            val tmp = File(stateFile.path + ".tmp")
            tmp.writeText(a.toString()); tmp.renameTo(stateFile)
        }
    }

    /** Relance la file (à l'ouverture de l'app, après un redémarrage du téléphone). */
    fun kick() { if (hasWork) { ensureService(); schedule() } }

    val hasWork get() = Cloud.hasWork || posting.get() > 0 ||
        synchronized(tasks) { tasks.any { it.status == Status.ACTIVE || it.status == Status.QUEUED || it.status == Status.SEEDING } }

    fun setSequential(id: String, on: Boolean) { find(id)?.let { it.sequential = on; TorrentEngine.refreshFlags(it) }; publish() }
    fun setSkipped(id: String, skip: Set<Int>) {
        find(id)?.let { it.skipFiles.clear(); it.skipFiles.addAll(skip); TorrentEngine.refreshFlags(it) }; save()
    }
    fun torrentFiles(id: String) = TorrentEngine.files(id)

    private fun ensureService() {
        runCatching { app.startForegroundService(Intent(app, DownloadService::class.java)) }
    }
}

/** Téléchargement terminé, gardé pour les statistiques. */
data class Finished(val name: String, val size: Long, val date: Long) {
    fun toJson(): JSONObject = JSONObject().put("n", name).put("s", size).put("d", date)
    companion object { fun from(o: JSONObject) = Finished(o.getString("n"), o.optLong("s"), o.optLong("d")) }
}

/** Dossier choisi dans le sélecteur système (identifiant d'arbre) → chemin de fichier ; null si ce n'est ni le téléphone ni une carte SD. */
fun treePath(authority: String?, docId: String): String? {
    if (authority == "com.android.providers.downloads.documents")
        return if (docId.startsWith("raw:")) docId.removePrefix("raw:") else if (docId == "downloads") "/storage/emulated/0/Download" else null
    if (authority != "com.android.externalstorage.documents") return null
    val vol = docId.substringBefore(':', "")
    val rel = docId.substringAfter(':', "").trim('/')
    val root = when (vol) {
        "" -> return null
        "primary" -> "/storage/emulated/0"
        "home" -> "/storage/emulated/0/Documents"
        else -> "/storage/$vol"
    }
    return if (rel.isEmpty()) root else "$root/$rel"
}

/** Chemin affiché : sans le préfixe du stockage interne. */
fun shortPath(p: String) = p.removePrefix("/storage/emulated/0/").removePrefix("/storage/")
