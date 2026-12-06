// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.concat.editor.MainActivity
import app.concat.editor.concat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** User-started analysis, with a visible notification and explicit cancellation. */
class AnalysisService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val job = concat.analysis
        if (intent?.action == CANCEL) {
            job.cancel(); return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Auto Clip analysis", NotificationManager.IMPORTANCE_LOW))
        val initial = notification(job.state.value)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ID, initial)
        if (watching == null) watching = scope.launch {
            job.state.collect { value ->
                if (value == null) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else if (Build.VERSION.SDK_INT < 33 ||
                    ContextCompat.checkSelfPermission(this@AnalysisService, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                    manager.notify(ID, notification(value))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        concat.analysis.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun notification(value: AnalysisProgress?): Notification {
        val open = PendingIntent.getActivity(this, 30,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("aiClipQueue", value?.owner?.startsWith("queue-") == true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 31,
            Intent(this, AnalysisService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val progress = value?.progress ?: 0f
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Auto Clip")
            .setContentText(value?.stage ?: "Preparing")
            .setProgress(1000, (progress * 1000).toInt(), progress <= 0)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancel)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val ID = 30
        private const val CHANNEL = "auto-clip"
        private const val CANCEL = "app.concat.editor.analysis.CANCEL"
    }
}
