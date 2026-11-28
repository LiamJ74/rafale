package com.liam.rafale

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.*

/** Service au premier plan : garde le process vivant tant qu'il reste du travail. */
class DownloadService : Service() {
    companion object { @Volatile var running = false }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wake: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Downloads.init(this)
        startForeground(Notifier.ID_PROGRESS, Notifier.progressNotification(this, Downloads.items.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        running = true
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rafale:dl").apply { acquire(6 * 3600_000L) }
        }
        scope.coroutineContext.cancelChildren()
        scope.launch {
            // s'arrête quand il n'y a plus rien à faire
            while (isActive) {
                delay(3000)
                if (!Downloads.hasWork) { stopSelf(); break }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        wake?.let { if (it.isHeld) it.release() }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
