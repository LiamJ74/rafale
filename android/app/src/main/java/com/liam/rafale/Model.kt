package com.liam.rafale

import androidx.annotation.StringRes
import org.json.JSONArray
import org.json.JSONObject

enum class Status { QUEUED, ACTIVE, SEEDING, PAUSED, DONE, ERROR }

/** Un morceau du fichier : [start, end] inclus, `pos` = prochain octet à écrire. */
class Segment(val start: Long, @Volatile var end: Long, @Volatile var pos: Long) {
    val remaining get() = end - pos + 1
    fun toJson() = JSONObject().put("s", start).put("e", end).put("p", pos)
    companion object {
        fun from(o: JSONObject) = Segment(o.getLong("s"), o.getLong("e"), o.getLong("p"))
    }
}

class Task(
    val id: String,
    val url: String,
    var name: String,
    val dir: String,
    val referrer: String? = null,
    val cookies: String? = null,
    val userAgent: String? = null,
    var connections: Int = 8,
    val createdAt: Long = System.currentTimeMillis(),
    val kind: String = "http",              // "http" | "torrent"
    val dest: String? = null,               // id du stockage cible (téléchargement « directement dans le stockage »)
    val folder: String? = null,             // dossier distant choisi pour ce téléchargement (null = celui du stockage)
) {
    @Volatile var torrentDone: Long = 0     // octets reçus (torrent)
    @Volatile var peers = 0
    @Volatile var seeds = 0
    @Volatile var lastByteAt = 0L           // pour détecter un serveur muet
    @Volatile var uploaded = 0L             // torrent : octets envoyés (ratio)
    @Volatile var upSpeed = 0L
    @Volatile var sequential = false        // torrent : pièces dans l'ordre (lecture pendant le téléchargement)
    val skipFiles: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()   // torrent : fichiers décochés
    val isTorrent get() = kind == "torrent"
    @Volatile var total: Long = -1          // -1 = inconnu
    @Volatile var status: Status = Status.QUEUED
    @Volatile var error: String? = null
    @Volatile var resumable = true
    @Volatile var speed: Long = 0
    @Volatile var activeConnections = 0
    @Volatile var finishedAt: Long = 0
    val segments = mutableListOf<Segment>()
    // téléchargement direct par morceaux : clé distante (null = copie complète) et état de l'envoi
    @Volatile var directKey: String? = null
    val directResume = Resume()
    @Volatile var sha256: String? = null    // calculé à la fin (réglage) ou à la demande

    val done: Long get() = if (isTorrent) torrentDone else synchronized(segments) {
        if (segments.isEmpty()) 0 else segments.sumOf { it.pos - it.start }
    }
    val progress: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    val path get() = "$dir/$name"
    val partPath get() = "$path.rafale"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("url", url).put("name", name).put("dir", dir)
        .put("referrer", referrer).put("cookies", cookies).put("ua", userAgent)
        .put("connections", connections).put("createdAt", createdAt).put("kind", kind).put("dest", dest).put("folder", folder).put("torrentDone", torrentDone)
        .put("uploaded", uploaded).put("sequential", sequential).put("skipFiles", JSONArray(skipFiles.toList()))
        .put("total", total).put("status", status.name).put("error", error)
        .put("resumable", resumable).put("finishedAt", finishedAt)
        .put("segments", JSONArray().apply { synchronized(segments) { segments.forEach { put(it.toJson()) } } })
        .put("directKey", directKey).put("dUploadId", directResume.uploadId).put("dEtags", JSONArray(directResume.etags.toList()))
        .put("dStarted", directResume.started).put("dOffset", directResume.offset).put("dMethod", directResume.method)
        .put("sha256", sha256).put("dFileId", directResume.fileId)

    companion object {
        fun from(o: JSONObject) = Task(
            o.getString("id"), o.getString("url"), o.getString("name"), o.getString("dir"),
            o.optString("referrer").ifEmpty { null }, o.optString("cookies").ifEmpty { null },
            o.optString("ua").ifEmpty { null }, o.optInt("connections", 8), o.optLong("createdAt"),
            o.optString("kind", "http"), o.optString("dest").ifEmpty { null },
            if (o.has("folder")) o.getString("folder") else null,   // "" = racine du stockage
        ).apply {
            torrentDone = o.optLong("torrentDone")
            uploaded = o.optLong("uploaded")
            sequential = o.optBoolean("sequential")
            o.optJSONArray("skipFiles")?.let { a -> for (i in 0 until a.length()) skipFiles.add(a.getInt(i)) }
            total = o.optLong("total", -1)
            status = Status.valueOf(o.optString("status", "QUEUED"))
            if (status == Status.ACTIVE) status = Status.QUEUED   // reprise après arrêt de l'app
            if (status == Status.SEEDING) status = Status.DONE
            error = o.optString("error").ifEmpty { null }
            resumable = o.optBoolean("resumable", true)
            finishedAt = o.optLong("finishedAt")
            val a = o.optJSONArray("segments") ?: JSONArray()
            for (i in 0 until a.length()) segments.add(Segment.from(a.getJSONObject(i)))
            directKey = o.optString("directKey").ifEmpty { null }
            directResume.uploadId = o.optString("dUploadId").ifEmpty { null }
            o.optJSONArray("dEtags")?.let { e -> for (i in 0 until e.length()) directResume.etags += e.getString(i) }
            directResume.started = o.optBoolean("dStarted")
            directResume.offset = o.optLong("dOffset")
            directResume.method = o.optString("dMethod").ifEmpty { null }
            sha256 = o.optString("sha256").ifEmpty { null }
            directResume.fileId = o.optString("dFileId").ifEmpty { null }
        }
    }
}

enum class Category(@StringRes val titleRes: Int, val exts: Set<String>) {
    VIDEO(R.string.cat_video, setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "ts")),
    MUSIC(R.string.cat_music, setOf("mp3", "flac", "m4a", "wav", "aac", "ogg", "opus")),
    DOCUMENT(R.string.cat_documents, setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub", "csv")),
    ARCHIVE(R.string.cat_archives, setOf("zip", "rar", "7z", "tar", "gz", "xz", "bz2")),
    APP(R.string.cat_apps, setOf("apk", "xapk", "apks", "apkm", "exe", "msi", "dmg", "iso", "xci", "nsp")),
    IMAGE(R.string.cat_images, setOf("jpg", "jpeg", "png", "gif", "webp", "heic")),
    OTHER(R.string.cat_other, emptySet());

    companion object {
        fun of(name: String): Category {
            val e = name.substringAfterLast('.', "").lowercase()
            return entries.firstOrNull { e in it.exts } ?: OTHER
        }
    }
}
