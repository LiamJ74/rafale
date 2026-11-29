package com.liam.rafale

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import kotlinx.coroutines.*

/** État résumé pour la tuile et le widget. */
private class Summary(c: Context, items: List<Item>) {
    val active: Int = items.count { it.status == Status.ACTIVE }
    val running: Boolean = items.any { it.status == Status.ACTIVE || it.status == Status.QUEUED }
    val speed: String = fmtSpeed(items.sumOf { it.speed })
    val count: String = c.resources.getQuantityString(R.plurals.active_count, active, active)
    val last: String? = Downloads.history.value.firstOrNull()?.name
    val key: String = "$active|$running|$speed|$last"
}

/** Widget d'écran d'accueil : redessiné à l'occasion des publications d'état existantes, jamais par minuterie. */
object Widgets {
    private var last = ""
    private var lastAt = 0L

    /** ≈ 1 appel/s quand ça tourne : mise à jour seulement si le contenu change, au plus toutes les 3 s. */
    @Synchronized fun update(c: Context, items: List<Item>, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAt < 3000) return
        val s = Summary(c, items)
        if (!force && s.key == last) return
        last = s.key; lastAt = now
        val mgr = AppWidgetManager.getInstance(c) ?: return
        val ids = mgr.getAppWidgetIds(ComponentName(c, RafaleWidget::class.java))
        if (ids.isEmpty()) return
        val v = RemoteViews(c.packageName, R.layout.widget).apply {
            setTextViewText(R.id.w_speed, s.speed)
            setTextViewText(R.id.w_count, s.count)
            setTextViewText(R.id.w_last, s.last?.let { c.getString(R.string.widget_last, it) } ?: "")
            setImageViewResource(R.id.w_toggle, if (s.running) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
            setContentDescription(R.id.w_toggle, c.getString(if (s.running) R.string.action_pause_all else R.string.action_resume_all))
            setOnClickPendingIntent(R.id.w_toggle, PendingIntent.getBroadcast(c, 7,
                Intent(c, ActionReceiver::class.java).setAction(ActionReceiver.TOGGLE), PendingIntent.FLAG_IMMUTABLE))
            setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(c, 0,
                Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
        }
        mgr.updateAppWidget(ids, v)
    }
}

class RafaleWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, mgr: AppWidgetManager, ids: IntArray) {
        Downloads.init(c)
        Widgets.update(c, Downloads.items.value, force = true)
    }
}

/** Tuile des réglages rapides : vitesse / nombre actifs ; tap = tout en pause / tout reprendre. */
class RafaleTile : TileService() {
    private var job: Job? = null

    override fun onStartListening() {
        Downloads.init(this)
        job?.cancel()
        // seulement tant que le panneau est ouvert
        job = CoroutineScope(Dispatchers.Main).launch { Downloads.items.collect { show(it) } }
    }

    override fun onStopListening() { job?.cancel(); job = null }

    override fun onClick() {
        Downloads.init(this)
        Downloads.toggleAll()
        show(Downloads.items.value)
    }

    private fun show(items: List<Item>) {
        val t = qsTile ?: return
        val s = Summary(this, items)
        t.state = if (s.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = getString(R.string.app_name)
        t.subtitle = when {
            s.active > 0 -> "${s.speed} · ${s.count}"
            s.running -> getString(R.string.status_queued)
            else -> getString(R.string.tile_idle)
        }
        t.updateTile()
    }
}
