package com.liam.rafale

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.FileProvider
import java.io.File

object Notifier {
    const val CH_PROGRESS = "progress"
    const val CH_DONE = "done"
    const val CH_STARTED = "started"
    const val ID_PROGRESS = 1
    private const val GROUP = "rafale.downloads"

    fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, c.getString(R.string.ch_progress), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, c.getString(R.string.ch_done), NotificationManager.IMPORTANCE_DEFAULT))
        // bandeau éphémère (sans voler le focus) quand une capture part sans confirmation
        nm.createNotificationChannel(NotificationChannel(CH_STARTED, c.getString(R.string.ch_started), NotificationManager.IMPORTANCE_HIGH))
    }

    /** Couleur d'accent des notifications : accentA du thème choisi. */
    private fun accent(c: Context) = runCatching { com.liam.rafale.ui.Themes.current(c).accentA.toArgb() }.getOrDefault(0)

    private fun openApp(c: Context) = PendingIntent.getActivity(c, 0,
        Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)

    private fun action(c: Context, act: String, id: String, label: String, icon: Int) =
        Notification.Action.Builder(Icon.createWithResource(c, icon), label,
            PendingIntent.getBroadcast(c, (act + id).hashCode(),
                Intent(c, ActionReceiver::class.java).setAction(act).putExtra("id", id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()

    /** Notification « résumé » portée par le service au premier plan. */
    fun progressNotification(c: Context, items: List<Item>): Notification {
        val active = items.filter { it.status == Status.ACTIVE }
        val queued = items.count { it.status == Status.QUEUED }
        val speed = active.sumOf { it.speed }
        val ups = Cloud.activeCount
        val text = when {
            active.isNotEmpty() -> "${c.getString(R.string.notif_running, active.size)} · ${fmtSpeed(speed)}" +
                if (queued > 0) " · " + c.getString(R.string.notif_queued, queued) else ""
            queued > 0 -> c.getString(R.string.notif_queued, queued)
            ups > 0 -> ""
            else -> c.getString(R.string.notif_ready)
        }.let { if (ups > 0) listOf(it, c.resources.getQuantityString(R.plurals.notif_uploads, ups, ups)).filter(String::isNotEmpty).joinToString(" · ") else it }
        return Notification.Builder(c, CH_PROGRESS).setColor(accent(c))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(c.getString(R.string.app_name)).setContentText(text)
            .setGroup(GROUP).setGroupSummary(true)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(openApp(c))
            .build()
    }

    private var lastPush = 0L
    private val shown = mutableSetOf<String>()

    /** Une notification par téléchargement actif / en pause, mise à jour ~1 fois par seconde. */
    fun progress(c: Context, items: List<Item>) {
        val now = System.currentTimeMillis()
        if (now - lastPush < 900) return
        lastPush = now
        val nm = c.getSystemService(NotificationManager::class.java)
        if (DownloadService.running) nm.notify(ID_PROGRESS, progressNotification(c, items))

        // ajout en masse : des milliers en file, Android n'en garde de toute façon qu'une cinquantaine
        val live = items.filter { it.status == Status.ACTIVE || it.status == Status.PAUSED || it.status == Status.QUEUED }
            .sortedBy { it.status != Status.ACTIVE }.take(20)
        for (i in live) {
            val pct = (i.progress * 100).toInt()
            val text = when (i.status) {
                Status.ACTIVE -> buildList {
                    add(if (i.total > 0) c.getString(R.string.size_of, fmtBytes(i.done), fmtBytes(i.total)) else fmtBytes(i.done))
                    add(fmtSpeed(i.speed))
                    i.eta?.let { add(c.getString(R.string.eta_left, fmtEta(it))) }
                }.joinToString(" · ")
                Status.PAUSED -> c.getString(R.string.notif_paused,
                    if (i.total > 0) c.getString(R.string.size_of, fmtBytes(i.done), fmtBytes(i.total)) else fmtBytes(i.done))
                else -> c.getString(R.string.status_queued)
            }
            val b = Notification.Builder(c, CH_PROGRESS).setColor(accent(c))
                .setSmallIcon(if (i.status == Status.ACTIVE) android.R.drawable.stat_sys_download else android.R.drawable.ic_media_pause)
                .setContentTitle(i.name)
                .setContentText(text)
                .setSubText(if (i.status == Status.ACTIVE && i.total > 0) c.getString(R.string.percent, pct) else null)
                .setProgress(100, pct, i.status == Status.ACTIVE && i.total <= 0)
                .setGroup(GROUP).setOnlyAlertOnce(true).setOngoing(i.status == Status.ACTIVE)
                .setContentIntent(openApp(c))
            if (i.status == Status.PAUSED) b.addAction(action(c, ActionReceiver.RESUME, i.id, c.getString(R.string.action_resume), android.R.drawable.ic_media_play))
            else b.addAction(action(c, ActionReceiver.PAUSE, i.id, c.getString(R.string.notif_pause), android.R.drawable.ic_media_pause))
            b.addAction(cancelAction(c, i.id))
            nm.notify(i.id.hashCode(), b.build())
            shown += i.id
        }
        // retirer celles des téléchargements disparus (le terminé/échec poste sa propre notif)
        val liveIds = live.map { it.id }.toSet()
        shown.filter { it !in liveIds }.forEach { id ->
            if (items.none { it.id == id && (it.status == Status.DONE || it.status == Status.ERROR) }) nm.cancel(id.hashCode())
            shown -= id
        }
    }

    /** « Annuler » : ouvre l'app sur la confirmation, sauf si l'utilisateur a choisi de ne plus être interrogé. */
    private fun cancelAction(c: Context, id: String): Notification.Action {
        if (!Downloads.settings.value.deleteAsk)
            return action(c, ActionReceiver.CANCEL, id, c.getString(R.string.notif_cancel), android.R.drawable.ic_menu_close_clear_cancel)
        val pi = PendingIntent.getActivity(c, ("rm$id").hashCode(),
            Intent(c, MainActivity::class.java).putExtra(MainActivity.EXTRA_REMOVE, id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(Icon.createWithResource(c, android.R.drawable.ic_menu_close_clear_cancel),
            c.getString(R.string.notif_cancel), pi).build()
    }

    // MARK: envois cloud

    private val upShown = mutableSetOf<String>()
    private fun upId(id: String) = ("up$id").hashCode()

    /** Une notification de progression par envoi en cours. */
    @Synchronized fun uploads(c: Context, ups: List<UploadItem>) {
        val nm = c.getSystemService(NotificationManager::class.java)
        val live = ups.filter { it.state == UState.UPLOADING || it.state == UState.QUEUED }
        for (u in live) {
            val where = Cloud.storage(u.storageId)?.displayName ?: ""
            val pct = (u.progress * 100).toInt()
            val text = if (u.state == UState.QUEUED) c.getString(R.string.status_queued)
                       else u.error ?: c.getString(R.string.size_of, fmtBytes(u.sent), fmtBytes(u.size))
            nm.notify(upId(u.id), Notification.Builder(c, CH_PROGRESS).setColor(accent(c))
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(c.getString(R.string.notif_uploading, u.name, where))
                .setContentText(text)
                .setSubText(c.getString(R.string.percent, pct))
                .setProgress(100, pct, u.state == UState.QUEUED)
                .setGroup(GROUP).setOnlyAlertOnce(true).setOngoing(true)
                .setContentIntent(openApp(c)).build())
            upShown += u.id
        }
        val liveIds = live.map { it.id }.toSet()
        upShown.filter { it !in liveIds }.forEach { id ->
            if (ups.none { it.id == id && (it.state == UState.DONE || it.state == UState.FAILED) }) nm.cancel(upId(id))
            upShown -= id
        }
        if (DownloadService.running) nm.notify(ID_PROGRESS, progressNotification(c, Downloads.items.value))
    }

    fun uploadDone(c: Context, u: Upload, where: String) {
        c.getSystemService(NotificationManager::class.java).notify(upId(u.id),
            Notification.Builder(c, CH_DONE).setColor(accent(c)).setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(c.getString(R.string.notif_upload_done)).setContentText("${u.name} → $where")
                .setAutoCancel(true).setContentIntent(openApp(c)).build())
    }

    fun uploadFailed(c: Context, u: Upload, message: String) {
        c.getSystemService(NotificationManager::class.java).notify(upId(u.id),
            Notification.Builder(c, CH_DONE).setColor(accent(c)).setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(c.getString(R.string.notif_upload_failed, u.name)).setContentText(message)
                .addAction(action(c, ActionReceiver.UPLOAD_RETRY, u.id, c.getString(R.string.action_retry), android.R.drawable.ic_popup_sync))
                .setAutoCancel(true).setContentIntent(openApp(c)).build())
    }

    fun cancelUpload(c: Context, id: String) = c.getSystemService(NotificationManager::class.java).cancel(upId(id))

    fun done(c: Context, t: Task) {
        val uri = runCatching { FileProvider.getUriForFile(c, "${c.packageName}.files", File(t.path)) }.getOrNull()
        val open = uri?.let {
            PendingIntent.getActivity(c, t.id.hashCode(),
                Intent(Intent.ACTION_VIEW).setDataAndType(it,
                    android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(t.path).extension.lowercase()) ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE)
        }
        val b = Notification.Builder(c, CH_DONE).setColor(accent(c))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(c.getString(R.string.notif_done)).setContentText("${t.name} · ${fmtBytes(t.total)}")
            .setAutoCancel(true).setContentIntent(open ?: openApp(c))
        open?.let { b.addAction(Notification.Action.Builder(null as Icon?, c.getString(R.string.action_open), it).build()) }
        c.getSystemService(NotificationManager::class.java).notify(t.id.hashCode(), b.build())
    }

    /** Extraction automatique : réussie ([error] null) ou impossible. */
    fun extracted(c: Context, name: String, error: String?, path: String = "") {
        c.getSystemService(NotificationManager::class.java).notify(("x$name").hashCode(),
            Notification.Builder(c, CH_DONE).setColor(accent(c))
                .setSmallIcon(if (error == null) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(c.getString(if (error == null) R.string.notif_extracted else R.string.notif_extract_failed, name))
                .setContentText(error ?: shortPath(path))
                .setAutoCancel(true).setContentIntent(openApp(c)).build())
    }

    fun startedId(id: String) = ("st$id").hashCode()

    /** « Téléchargement lancé » + Annuler (supprime le job et le fichier partiel), comme le StartedToast du Mac. */
    fun started(c: Context, id: String, name: String) {
        c.getSystemService(NotificationManager::class.java).notify(startedId(id),
            Notification.Builder(c, CH_STARTED).setColor(accent(c)).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(c.getString(R.string.notif_started)).setContentText(name)
                .addAction(action(c, ActionReceiver.ABORT, id, c.getString(R.string.notif_cancel), android.R.drawable.ic_menu_close_clear_cancel))
                .setTimeoutAfter(8000).setAutoCancel(true).setContentIntent(openApp(c)).build())
    }

    fun failed(c: Context, t: Task) {
        c.getSystemService(NotificationManager::class.java).notify(t.id.hashCode(),
            Notification.Builder(c, CH_DONE).setColor(accent(c)).setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(c.getString(R.string.notif_failed, t.name)).setContentText(t.error ?: c.getString(R.string.error_generic))
                .addAction(action(c, ActionReceiver.RESUME, t.id, c.getString(R.string.action_retry), android.R.drawable.ic_popup_sync))
                .setAutoCancel(true).setContentIntent(openApp(c)).build())
    }
}

/** Boutons des notifications. */
class ActionReceiver : BroadcastReceiver() {
    companion object {
        const val PAUSE = "com.liam.rafale.PAUSE"
        const val RESUME = "com.liam.rafale.RESUME"
        const val CANCEL = "com.liam.rafale.CANCEL"
        const val UPLOAD_RETRY = "com.liam.rafale.UPLOAD_RETRY"
        const val ABORT = "com.liam.rafale.ABORT"
        const val TOGGLE = "com.liam.rafale.TOGGLE"
    }
    override fun onReceive(c: Context, i: Intent) {
        Downloads.init(c)
        if (i.action == TOGGLE) { Downloads.toggleAll(); return }
        val id = i.getStringExtra("id") ?: return
        when (i.action) {
            PAUSE -> Downloads.pause(id)
            RESUME -> Downloads.resume(id)
            UPLOAD_RETRY -> {
                Cloud.retry(id)
                Notifier.cancelUpload(c, id)
            }
            CANCEL -> {
                // n'arrive que si « Ne plus demander » est coché : on applique le choix mémorisé
                Downloads.remove(id, Downloads.settings.value.deleteFiles)
                c.getSystemService(NotificationManager::class.java).cancel(id.hashCode())
            }
            ABORT -> {
                // « Annuler » de la notification « Téléchargement lancé » : job et fichier partiel supprimés
                Downloads.remove(id, deleteFile = true)
                val nm = c.getSystemService(NotificationManager::class.java)
                nm.cancel(id.hashCode()); nm.cancel(Notifier.startedId(id))
            }
        }
    }
}

/** Unités localisées : o/Ko/Mo… en français, B/KB/MB… ailleurs. */
fun fmtBytes(b: Long): String {
    val u = Downloads.app.resources.getStringArray(R.array.byte_units)
    if (b < 1024) return "$b ${u[0]}"
    var v = b / 1024.0; var i = 1
    while (v >= 1024 && i < u.lastIndex) { v /= 1024; i++ }
    return String.format(java.util.Locale.getDefault(), if (v >= 100) "%.0f %s" else "%.1f %s", v, u[i])
}
fun fmtSpeed(b: Long) = "${fmtBytes(b)}/s"
fun fmtEta(s: Long) = when {
    s >= 3600 -> "${s / 3600} h ${s % 3600 / 60} min"
    s >= 60 -> "${s / 60} min ${s % 60} s"
    else -> "$s s"
}
