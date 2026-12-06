// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.concat.editor.MainActivity
import app.concat.editor.R
import app.concat.editor.concat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** User-started analysis, with a visible notification and a bounded CPU wake lease.
 * A stopped service pauses the process-owned worker instead of leaving it running unprotected. */
class AnalysisService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var watchedOwner: String? = null
    private var latestStartId: Int = 0
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val job = concat.analysis
        if (intent?.action == CANCEL) {
            intent.getStringExtra("analysisOwner")?.let(job::cancel)
            if (job.state.value?.background != true) stopSelf(startId)
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        channels(this)
        val initial = job.state.value
        watchedOwner = initial?.takeIf { it.background }?.owner
        try {
            val notification = notification(initial)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, notification)
            // No screen lock. Keep CPU awake while the owner is doing user-requested work;
            // time-bounded even if the service fails before its normal release path.
            if (wake?.isHeld != true && initial?.background == true) {
                wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "${packageName}:AutoClip").apply {
                    setReferenceCounted(false)
                    acquire(6L * 60 * 60 * 1000)
                }
            }
        } catch (_: Exception) {
            watchedOwner?.let(job::cancel)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (watching == null) watching = scope.launch {
            job.state.collect { value ->
                if (value == null || !value.background) {
                    watchedOwner = null
                    wake?.let { if (it.isHeld) it.release() }
                    wake = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(latestStartId)
                } else {
                    watchedOwner = value.owner
                    if (canNotify(this@AnalysisService)) manager.notify(ID, notification(value))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        watchedOwner?.let(concat.analysis::cancel)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        // An OS/service termination may not kill the app process. Stop active work and
        // let its controller unwind/checkpoint before the queue can be claimed again.
        watchedOwner?.let(concat.analysis::cancel)
        scope.cancel()
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        super.onDestroy()
    }

    private fun notification(value: AnalysisProgress?): Notification {
        val open = openIntent(this, value?.jobId, value?.owner?.startsWith("queue-") == true)
        val cancelIntent = Intent(this, AnalysisService::class.java).setAction(CANCEL)
        value?.owner?.let { cancelIntent.putExtra("analysisOwner", it).setData(Uri.parse("concat://ai-clip/cancel/$it")) }
        val cancel = PendingIntent.getService(this, 31, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val progress = value?.progress ?: 0f
        val stage = value?.stage ?: getString(R.string.aiClipQueue_preparing)
        val detail = if (value?.jobId != null)
            "$stage · " + getString(R.string.aiClipQueue_waiting_count, value.waiting) else stage
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(value?.jobName ?: getString(R.string.phoneAiClip_aiClip))
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setProgress(1000, (progress * 1000).toInt(), progress <= 0)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(
                if (value?.owner?.startsWith("queue-") == true) R.string.phoneAiClip_pauseAll else R.string.phoneAiClip_cancel), cancel)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val ID = 30
        private const val CHANNEL = "auto-clip"
        private const val FINISHED_CHANNEL = "auto-clip-finished"
        private const val CANCEL = "app.concat.editor.analysis.CANCEL"

        private fun canNotify(context: Context) = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        private fun channels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,
                context.getString(R.string.aiClipQueue_processing_channel), NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel(FINISHED_CHANNEL,
                context.getString(R.string.aiClipQueue_completed_channel), NotificationManager.IMPORTANCE_DEFAULT))
        }

        private fun openIntent(context: Context, jobId: String?, queue: Boolean): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("aiClipQueue", queue || jobId != null)
            if (jobId != null) intent.setData(Uri.parse("concat://ai-clip/job/$jobId")).putExtra("aiClipJobId", jobId)
            return PendingIntent.getActivity(context, 30, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        internal fun clearFinished(context: Context, id: String) {
            runCatching { context.getSystemService(NotificationManager::class.java).cancel(id, 1) }
        }

        internal fun notifyFinished(context: Context, job: ClipQueueJob) {
            if (!canNotify(context)) return
            val label = when (job.status) {
                ClipJobStatus.REVIEW -> R.string.aiClipQueue_review_ready
                ClipJobStatus.COMPLETE -> R.string.aiClipQueue_completed
                ClipJobStatus.FAILED -> R.string.aiClipQueue_failed
                else -> return
            }
            // The notification is advisory and must never make a saved job fail.
            runCatching {
                channels(context)
                context.getSystemService(NotificationManager::class.java).notify(job.id, 1,
                    NotificationCompat.Builder(context, FINISHED_CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle(job.input.name)
                        .setContentText(context.getString(label))
                        .setContentIntent(openIntent(context, job.id, true))
                        .setAutoCancel(true).build())
            }
        }
    }
}
