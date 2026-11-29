package com.liam.rafale

import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.jcraft.jsch.JSchException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Secrets des stockages chiffrés en AES-GCM par une clé Android Keystore (non exportable). */
object Secrets {
    private const val ALIAS = "rafale.cloud"
    private val file get() = File(Downloads.app.filesDir, "cloud-secrets.json")

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    private fun all() = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }

    @Synchronized fun put(id: String, value: String) {
        val o = all()
        if (value.isEmpty()) o.remove(id) else {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            o.put(id, Base64.encodeToString(c.iv + c.doFinal(value.toByteArray()), Base64.NO_WRAP))
        }
        file.writeText(o.toString())
    }

    @Synchronized fun get(id: String): String = runCatching {
        val blob = Base64.decode(all().getString(id), Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, 12))
        String(c.doFinal(blob, 12, blob.size - 12))
    }.getOrDefault("")
}

enum class UState { QUEUED, UPLOADING, DONE, FAILED }

/** Envoi (état mutable, côté moteur). */
class Upload(
    val id: String, val name: String, val localPath: String, val storageId: String, val key: String,
    val size: Long, val deleteLocalAfter: Boolean, val taskId: String?,
) {
    @Volatile var sent = 0L
    @Volatile var state = UState.QUEUED
    @Volatile var error: String? = null
    var date = System.currentTimeMillis()
    var attempts = 0
    val resume = Resume()

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("localPath", localPath)
        .put("storageId", storageId).put("key", key).put("size", size).put("deleteLocalAfter", deleteLocalAfter)
        .put("taskId", taskId).put("sent", sent).put("state", state.name).put("error", error).put("date", date)
        .put("uploadId", resume.uploadId).put("etags", JSONArray(resume.etags)).put("started", resume.started).put("fileId", resume.fileId)

    companion object {
        fun from(o: JSONObject) = Upload(o.getString("id"), o.getString("name"), o.getString("localPath"),
            o.getString("storageId"), o.getString("key"), o.optLong("size"), o.optBoolean("deleteLocalAfter"),
            o.optString("taskId").ifEmpty { null }).apply {
            sent = o.optLong("sent")
            state = runCatching { UState.valueOf(o.getString("state")) }.getOrDefault(UState.FAILED)
            error = o.optString("error").ifEmpty { null }
            date = o.optLong("date", date)
            resume.uploadId = o.optString("uploadId").ifEmpty { null }
            o.optJSONArray("etags")?.let { a -> for (i in 0 until a.length()) resume.etags += a.getString(i) }
            resume.started = o.optBoolean("started")
            resume.fileId = o.optString("fileId").ifEmpty { null }
        }
    }
}

/** Instantané pour l'UI. */
data class UploadItem(
    val id: String, val name: String, val storageId: String, val key: String, val size: Long, val sent: Long,
    val date: Long, val state: UState, val error: String?, val taskId: String?,
) {
    val progress get() = if (size > 0) (sent.toFloat() / size).coerceIn(0f, 1f) else 0f
}

fun Storage.toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("kind", kind.name)
    .put("endpoint", endpoint).put("region", region).put("bucket", bucket).put("accessKey", accessKey)
    .put("pathStyle", pathStyle).put("url", url).put("host", host).put("port", port).put("tls", tls)
    .put("user", user).put("folder", folder).put("mode", mode.name)
    .put("autoCategories", JSONArray(autoCategories.toList())).put("deleteLocal", deleteLocal).put("hostKey", hostKey)
    .put("chunkMethod", chunkMethod).put("driveId", driveId)

fun storageFrom(o: JSONObject): Storage {
    val z = Storage()
    return Storage(o.optString("id", z.id), o.optString("name"),
        runCatching { Kind.valueOf(o.getString("kind")) }.getOrDefault(Kind.S3),
        o.optString("endpoint"), o.optString("region", z.region), o.optString("bucket"), o.optString("accessKey"),
        o.optBoolean("pathStyle", true), o.optString("url"), o.optString("driveId"), o.optString("host"), o.optInt("port"), o.optBoolean("tls"),
        o.optString("user"), o.optString("folder"),
        runCatching { Mode.valueOf(o.getString("mode")) }.getOrDefault(Mode.MANUAL),
        o.optJSONArray("autoCategories")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet(),
        o.optBoolean("deleteLocal"), o.optString("hostKey").ifEmpty { null }, o.optString("chunkMethod"))
}

/** Stockages et file d'envois. Les envois tournent dans le service au premier plan de Downloads. */
object Cloud {
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(2)                       // envois simultanés
    private val list = mutableListOf<Upload>()
    private val jobs = ConcurrentHashMap<String, Job>()

    private val _storages = MutableStateFlow<List<Storage>>(emptyList())
    val storages: StateFlow<List<Storage>> = _storages
    private val _uploads = MutableStateFlow<List<UploadItem>>(emptyList())
    val uploads: StateFlow<List<UploadItem>> = _uploads

    private val storagesFile get() = File(app.filesDir, "cloud-storages.json")
    private val uploadsFile get() = File(app.filesDir, "cloud-uploads.json")
    /** Dossier tampon des téléchargements « directement dans le stockage ». */
    val bufferDir: File get() = File(app.getExternalFilesDir(null) ?: app.filesDir, "buffer")

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        runCatching {
            val a = JSONArray(storagesFile.readText())
            _storages.value = (0 until a.length()).map { storageFrom(a.getJSONObject(it)) }
        }
        runCatching {
            val a = JSONArray(uploadsFile.readText())
            for (i in 0 until a.length()) list += Upload.from(a.getJSONObject(i))
        }
        publish()
        // envois coupés par l'arrêt de l'app : ils reprennent (S3 multipart / FTP / SFTP là où ils en étaient)
        val pending = synchronized(list) { list.filter { it.state == UState.UPLOADING || it.state == UState.QUEUED } }
        if (pending.isNotEmpty()) { pending.forEach(::start); ensureService() }
    }

    val hasWork get() = synchronized(list) { list.any { it.state == UState.UPLOADING || it.state == UState.QUEUED } }
    val activeCount get() = synchronized(list) { list.count { it.state == UState.UPLOADING || it.state == UState.QUEUED } }

    fun storage(id: String?) = _storages.value.firstOrNull { it.id == id }
    /** Stockage cible du téléchargement, avec le dossier distant choisi à la capture s'il y en a un. */
    fun target(t: Task) = storage(t.dest)?.let { s -> t.folder?.let { s.copy(folder = it) } ?: s }
    val directTargets get() = _storages.value

    // MARK: stockages

    fun save(s: Storage, secret: String) {
        Secrets.put(s.id, secret)
        val l = _storages.value.toMutableList()
        val i = l.indexOfFirst { it.id == s.id }
        if (i >= 0) l[i] = s else l += s
        _storages.value = l
        saveStorages()
    }

    fun remove(s: Storage) {
        Secrets.put(s.id, "")
        _storages.value = _storages.value.filter { it.id != s.id }
        saveStorages()
    }

    fun setHostKey(id: String, key: String) {
        _storages.value = _storages.value.map { if (it.id == id) it.copy(hostKey = key) else it }
        saveStorages()
    }

    private fun saveStorages() = runCatching {
        storagesFile.writeText(JSONArray().apply { _storages.value.forEach { put(it.toJson()) } }.toString())
    }

    /** [chunkMethod] : méthode WebDAV détectée ; [chunkLabel] : envoi par morceaux affiché (null = copie complète). */
    class TestResult(val error: String?, val hostKey: String?, val chunkMethod: String = "", val chunkLabel: String? = null)

    /** Envoie puis supprime un petit fichier : vérifie l'adresse, les identifiants et le droit d'écriture. */
    suspend fun test(s: Storage, secret: String): TestResult = withContext(Dispatchers.IO) {
        val tmp = File(app.cacheDir, "rafale-test.txt").apply { writeText("Rafale\n") }
        var seen: String? = null
        try {
            val b = backend(s, secret) { seen = it }
            val key = s.key(".rafale-test.txt")
            b.upload(tmp, key, Resume()) {}
            b.delete(key)
            val m = if (b is WebDavBackend) b.detectChunking(app.cacheDir) else ""
            TestResult(null, seen, m, chunkLabel(s.copy(chunkMethod = m)))
        } catch (e: Exception) {
            TestResult(human(e), seen)
        } finally { tmp.delete() }
    }

    // MARK: téléchargement direct par morceaux (piloté par Engine)

    fun chunkLabel(s: Storage): String? = when (s.kind) {
        Kind.S3 -> "S3 multipart"
        Kind.FTP -> "FTP APPE"
        Kind.SFTP -> "SFTP"
        Kind.SCP -> null
        Kind.KDRIVE -> "kDrive (sessions)"
        Kind.WEBDAV -> when (s.chunkMethod) {
            WebDavBackend.NEXTCLOUD -> "Nextcloud/ownCloud"
            WebDavBackend.PATCH -> "SabreDAV PATCH"
            WebDavBackend.RANGE -> "PUT Content-Range"
            else -> null
        }
    }

    /** Le stockage accepte-t-il l'envoi par morceaux ? WebDAV jamais testé : détection maintenant, mémorisée. */
    fun chunkable(s: Storage): Boolean {
        if (s.kind == Kind.WEBDAV && s.chunkMethod.isEmpty()) {
            val m = runCatching { WebDavBackend(s, Secrets.get(s.id)).detectChunking(app.cacheDir) }.getOrNull() ?: return false
            _storages.value = _storages.value.map { if (it.id == s.id) it.copy(chunkMethod = m) else it }
            saveStorages()
            return m in WebDavBackend.CHUNKED
        }
        return chunkLabel(s) != null
    }

    /** Sous-dossiers distants de [folder] (navigateur de dossiers). */
    suspend fun dirs(s: Storage, folder: String, secret: String = Secrets.get(s.id)): List<String> = withContext(Dispatchers.IO) {
        backend(s, secret) { setHostKey(s.id, it) }.dirs(cleanFolder(folder))
    }

    fun backendFor(s: Storage) = backend(s, Secrets.get(s.id)) { setHostKey(s.id, it) }

    /** Envoi direct terminé : l'envoi apparaît comme réussi (lien, suppression distante). */
    fun directDone(t: Task, s: Storage) {
        val u = Upload(UUID.randomUUID().toString(), t.name, t.path, s.id, t.directKey!!, t.total, false, t.id)
        u.state = UState.DONE; u.sent = u.size; u.resume.fileId = t.directResume.fileId
        synchronized(list) { list.add(0, u) }
        publish(true); persist()
        Notifier.uploadDone(app, u, s.displayName)
    }

    /** Job supprimé avant la fin : abandon côté serveur (multipart S3, dossier Nextcloud, fichier partiel). */
    fun abortDirect(t: Task) {
        val s = storage(t.dest) ?: return
        runCatching { backendFor(s).abort(t.directKey ?: return, t.directResume) }
    }

    // MARK: envois

    /** Téléchargement terminé : envoi vers les stockages en mode automatique. */
    fun downloadFinished(path: String, name: String) {
        for (s in _storages.value) if (s.accepts(name)) enqueue(path, name, s, s.deleteLocal, null)
    }

    /** Envoie un fichier (ou chaque fichier d'un dossier de torrent, en gardant l'arborescence). */
    fun enqueue(path: String, name: String, s: Storage, deleteLocal: Boolean, taskId: String?) {
        val f = File(path)
        val files = if (f.isDirectory) f.walkTopDown().filter { it.isFile }.map { it to "$name/${it.relativeTo(f).path}" }.toList()
                    else listOf(f to name)
        for ((file, rel) in files) {
            val u = Upload(UUID.randomUUID().toString(), file.name, file.path, s.id, s.key(rel), file.length(), deleteLocal, taskId)
            synchronized(list) { list.add(0, u) }
            start(u)
        }
        if (files.isEmpty()) {
            // fichier disparu : on le montre en échec plutôt que de l'ignorer
            val u = Upload(UUID.randomUUID().toString(), name, path, s.id, s.key(name), 0, deleteLocal, taskId)
            u.state = UState.FAILED; u.error = app.getString(R.string.cloud_err_local_missing)
            synchronized(list) { list.add(0, u) }
        }
        publish(); persist(); ensureService()
    }

    fun retry(id: String) {
        val u = find(id) ?: return
        u.attempts = 0
        start(u); publish(); persist(); ensureService()
    }

    fun forget(id: String) {
        val u = find(id) ?: return
        jobs.remove(id)?.cancel()
        synchronized(list) { list.remove(u) }
        // parties S3 orphelines : on les abandonne côté serveur
        if (u.resume.uploadId != null) storage(u.storageId)?.let { s ->
            scope.launch { runCatching { backend(s, Secrets.get(s.id)).abort(u.key, u.resume) } }
        }
        Notifier.cancelUpload(app, id)
        publish(); persist()
    }

    /** Supprime le fichier du stockage puis retire l'envoi. null = OK, sinon message d'erreur. */
    suspend fun deleteRemote(id: String): String? = withContext(Dispatchers.IO) {
        val u = find(id) ?: return@withContext null
        val s = storage(u.storageId) ?: run { forget(id); return@withContext null }
        try { backend(s, Secrets.get(s.id)) { setHostKey(s.id, it) }.delete(u.key); forget(id); null }
        catch (e: Exception) { human(e) }
    }

    fun link(id: String): String? {
        val u = find(id) ?: return null
        val s = storage(u.storageId) ?: return null
        return runCatching { backend(s, Secrets.get(s.id)).let { if (it is KDriveBackend) it.link(u.key, u.resume.fileId) else it.link(u.key) } }.getOrNull()
    }

    private fun find(id: String) = synchronized(list) { list.firstOrNull { it.id == id } }

    private fun start(u: Upload) {
        jobs.remove(u.id)?.cancel()
        u.state = UState.QUEUED; u.error = null
        jobs[u.id] = scope.launch { gate.withPermit { run(u) } }
    }

    private suspend fun run(u: Upload) {
        val s = storage(u.storageId) ?: return fail(u, app.getString(R.string.cloud_err_storage_gone))
        val file = File(u.localPath)
        if (!file.isFile) return fail(u, app.getString(R.string.cloud_err_local_missing))
        val job = currentCoroutineContext()[Job]!!
        u.state = UState.UPLOADING; u.date = System.currentTimeMillis()
        publish(true)
        while (true) {
            try {
                val b = backend(s, Secrets.get(s.id)) { setHostKey(s.id, it) }
                b.upload(file, u.key, u.resume) { sent ->
                    if (!job.isActive) throw CancellationException()
                    u.sent = sent
                    tick()
                }
                u.state = UState.DONE; u.sent = u.size; u.error = null; u.date = System.currentTimeMillis()
                persist(); publish(true)
                Notifier.uploadDone(app, u, s.displayName)
                deleteLocalIfDone(u.localPath)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!job.isActive) return
                // erreurs passagères (réseau, 5xx) : 3 nouvelles tentatives espacées, reprise là où l'envoi s'est arrêté
                if (transient(e, s.kind) && u.attempts < 3) {
                    u.attempts++
                    u.error = app.getString(R.string.cloud_retrying, u.attempts, human(e))
                    persist(); publish(true)
                    delay(5_000L * (1 shl (2 * (u.attempts - 1))))     // 5 s, 20 s, 80 s
                    continue
                }
                return fail(u, human(e))
            }
        }
    }

    fun transient(e: Exception, kind: Kind): Boolean = when (e) {
        // FTP : 4xx = refus passager, 5xx = définitif ; HTTP : 429 et 5xx sont passagers ; SSH : codes SFTP définitifs
        is CloudException -> e.reason == Reason.HTTP && when (kind) {
            Kind.FTP -> e.code in 400..499
            Kind.S3, Kind.WEBDAV, Kind.KDRIVE -> e.code == 429 || e.code >= 500
            else -> false
        }
        is UnknownHostException -> false
        is JSchException -> true
        is IOException -> true
        else -> false
    }

    private fun fail(u: Upload, message: String) {
        u.state = UState.FAILED; u.error = message
        persist(); publish(true)
        Notifier.uploadFailed(app, u, message)
    }

    /** Supprime le fichier local quand tous ses envois (demandant la suppression) ont réussi. */
    private fun deleteLocalIfDone(path: String) {
        val same = synchronized(list) { list.filter { it.localPath == path } }
        if (same.none { it.deleteLocalAfter } || same.any { it.state != UState.DONE }) return
        val f = File(path)
        f.delete()
        // dossier tampon : on remonte en supprimant les dossiers vides (torrent multi-fichiers)
        val buf = bufferDir.canonicalFile
        var p = f.parentFile?.canonicalFile
        while (p != null && p != buf && p.path.startsWith(buf.path) && (p.list()?.isEmpty() == true)) {
            p.delete(); p = p.parentFile
        }
    }

    // MARK: état

    private var lastTick = 0L
    private var lastSave = 0L
    private fun tick() {
        val now = System.currentTimeMillis()
        if (now - lastTick < 500) return
        lastTick = now
        publish(true)
        if (now - lastSave > 5_000) { lastSave = now; persist() }   // garde les parties S3 envoyées pour la reprise
    }

    private fun publish(notify: Boolean = false) {
        _uploads.value = synchronized(list) {
            list.map { UploadItem(it.id, it.name, it.storageId, it.key, it.size, it.sent, it.date, it.state, it.error, it.taskId) }
        }
        if (notify) Notifier.uploads(app, _uploads.value)
    }

    @Synchronized private fun persist() {
        runCatching {
            val a = JSONArray().apply { synchronized(list) { list.take(1000).forEach { put(it.toJson()) } } }
            val tmp = File(uploadsFile.path + ".tmp")
            tmp.writeText(a.toString()); tmp.renameTo(uploadsFile)
        }
    }

    private fun ensureService() {
        runCatching { app.startForegroundService(Intent(app, DownloadService::class.java)) }
    }

    fun human(e: Exception): String = when (e) {
        is CloudException -> when (e.reason) {
            Reason.AUTH -> app.getString(R.string.cloud_err_auth)
            Reason.DENIED -> e.detail?.let { app.getString(R.string.cloud_err_denied_detail, it) } ?: app.getString(R.string.cloud_err_denied)
            Reason.NOT_FOUND -> app.getString(R.string.cloud_err_not_found)
            Reason.BAD_CONFIG -> app.getString(R.string.cloud_err_config)
            Reason.BAD_RESPONSE -> app.getString(R.string.cloud_err_response)
            Reason.HOST_KEY_CHANGED -> app.getString(R.string.cloud_err_host_key)
            Reason.HTTP -> listOfNotNull(app.getString(R.string.err_http, e.code), e.detail).joinToString(" : ")
        }
        is UnknownHostException -> app.getString(R.string.cloud_err_host)
        is ConnectException -> app.getString(R.string.cloud_err_refused)
        is java.net.SocketTimeoutException -> app.getString(R.string.err_timeout)
        is javax.net.ssl.SSLException -> app.getString(R.string.cloud_err_tls, e.message ?: "")
        else -> e.message ?: e.javaClass.simpleName
    }
}
