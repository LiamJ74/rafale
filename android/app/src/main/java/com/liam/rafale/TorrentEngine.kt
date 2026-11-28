package com.liam.rafale

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Torrents et liens magnet via libtorrent (session partagée, démarrée à la demande). */
object TorrentEngine {
    private var current: Settings = Settings()
    private val session by lazy { SessionManager(false).apply { start(SessionParams(pack(current))) } }
    private val handles = ConcurrentHashMap<String, TorrentHandle>()
    private val infos = ConcurrentHashMap<String, TorrentInfo>()

    /** Trackers publics ajoutés aux torrents (option « trackers supplémentaires »). */
    private val publicTrackers = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
    )

    private fun pack(s: Settings) = SettingsPack().apply {
        listenInterfaces(if (s.listenPort > 0) "0.0.0.0:${s.listenPort},[::]:${s.listenPort}" else "0.0.0.0:0,[::]:0")
        setBoolean(settings_pack.bool_types.enable_dht.swigValue(), s.dht)
        setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), s.lsd)
        setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), s.utp)
        setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), s.utp)
        val policy = when (s.encryption) {
            0 -> settings_pack.enc_policy.pe_forced
            2 -> settings_pack.enc_policy.pe_disabled
            else -> settings_pack.enc_policy.pe_enabled
        }.swigValue()
        setInteger(settings_pack.int_types.out_enc_policy.swigValue(), policy)
        setInteger(settings_pack.int_types.in_enc_policy.swigValue(), policy)
        connectionsLimit(s.maxPeers)
        uploadRateLimit(s.uploadLimitKBs * 1024)
        downloadRateLimit(s.speedLimitKBs * 1024)
    }

    /** Réglages modifiés : appliqués à chaud à la session. */
    fun apply(s: Settings) {
        current = s
        if (handles.isNotEmpty()) runCatching { session.applySettings(pack(s)) }
    }

    fun files(taskId: String): List<Pair<String, Long>>? = infos[taskId]?.files()?.let { fs ->
        (0 until fs.numFiles()).map { fs.filePath(it) to fs.fileSize(it) }
    }

    /** Applique séquentiel + fichiers décochés au torrent en cours. */
    fun refreshFlags(task: Task) {
        val h = handles[task.id] ?: return
        if (task.sequential) h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) else h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        val n = infos[task.id]?.numFiles() ?: return
        h.prioritizeFiles(Array(n) { if (it in task.skipFiles) Priority.IGNORE else Priority.DEFAULT })
    }

    /**
     * Télécharge `task.url` (magnet: ou chemin d'un .torrent), appelle [onDownloaded] à la fin du téléchargement,
     * puis partage selon les réglages (ratio / durée) avant de retirer le torrent de la session.
     */
    suspend fun run(task: Task, settings: Settings, onChange: () -> Unit, onDownloaded: () -> Unit) {
        current = settings
        task.status = Status.ACTIVE
        task.error = null
        onChange()
        val dir = File(task.dir).apply { mkdirs() }

        val info: TorrentInfo = if (task.url.startsWith("magnet:")) {
            if (task.name.isBlank()) task.name = Downloads.app.getString(R.string.torrent_fetching_meta)
            onChange()
            var data: ByteArray? = null
            for (i in 0 until 12) {                       // ~2 min, par tranches pour rester annulable
                currentCoroutineContext().ensureActive()
                data = session.fetchMagnet(task.url, 10, dir)
                if (data != null) break
            }
            TorrentInfo.bdecode(data ?: throw java.io.IOException(Downloads.app.getString(R.string.torrent_no_peers)))
        } else {
            TorrentInfo(File(task.url))
        }
        infos[task.id] = info
        task.name = info.name()
        task.total = info.totalSize()
        onChange()

        val prio = Array(info.numFiles()) { if (it in task.skipFiles) Priority.IGNORE else Priority.DEFAULT }
        session.download(info, dir, null, prio, null, if (task.sequential) TorrentFlags.SEQUENTIAL_DOWNLOAD else org.libtorrent4j.swig.torrent_flags_t())
        var downloaded = false
        var seedStart = 0L
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val h = handles[task.id] ?: session.find(info.infoHash())?.also { h ->
                    handles[task.id] = h
                    if (current.extraTrackers) publicTrackers.forEach { runCatching { h.addTracker(AnnounceEntry(it)) } }
                }
                val st = h?.status()
                if (st != null) {
                    task.torrentDone = st.totalWantedDone()
                    task.speed = st.downloadRate().toLong()
                    task.upSpeed = st.uploadRate().toLong()
                    task.uploaded = st.allTimeUpload()
                    task.peers = st.numPeers()
                    task.seeds = st.numSeeds()
                    task.activeConnections = st.numPeers()
                    if (task.speed > 0) task.lastByteAt = System.currentTimeMillis()
                    val finished = st.isFinished || st.state() == TorrentStatus.State.SEEDING
                    if (finished && !downloaded) {
                        downloaded = true
                        task.torrentDone = task.total
                        task.finishedAt = System.currentTimeMillis()
                        onDownloaded()
                        if (current.seedRatio <= 0f) break      // pas de partage après la fin
                        task.status = Status.SEEDING
                        seedStart = System.currentTimeMillis()
                    }
                    if (downloaded) {
                        val ratio = if (task.total > 0) task.uploaded.toFloat() / task.total else 0f
                        val timeUp = current.seedMinutes > 0 && System.currentTimeMillis() - seedStart > current.seedMinutes * 60_000L
                        if (ratio >= current.seedRatio || timeUp) break
                    }
                }
                onChange()
                delay(1000)
            }
        } finally {
            // pause / annulation / fin : on retire le torrent de la session (fichiers conservés, reprise par revérification)
            handles.remove(task.id)?.let { runCatching { session.remove(it) } }
            task.speed = 0; task.upSpeed = 0
        }
        task.status = Status.DONE
        onChange()
    }
}
