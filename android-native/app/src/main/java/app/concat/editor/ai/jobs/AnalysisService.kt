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
import android.util.Log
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
    private val leases = AnalysisLeaseGuard()
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val job = concat.analysis
        if (intent?.action == CANCEL) {
            intent.getStringExtra(OWNER)?.let(job::cancel)
            if (job.state.value?.background != true) stopSelf(startId)
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        channels(this)
        val initial = job.state.value?.takeIf { it.background }
        val requested = intent?.getStringExtra(OWNER)
        // Intent delivery is asynchronous. A service created by an old lease must
        // never claim, watch or cancel a newer lease simply by reading StateFlow.
        val accepted = leases.accept(requested, initial?.owner)
        if (!accepted && leases.owner != null && leases.owner == initial?.owner) return START_NOT_STICKY
        watching?.cancel()
        watching = null
        releaseWake()
        try {
            val notification = notification(initial?.takeIf { accepted })
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, notification)
            if (!accepted) {
                leases.clear()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                "${packageName}:AutoClip").apply {
                setReferenceCounted(false)
                acquire(6L * 60 * 60 * 1000)
            }
        } catch (failure: Exception) {
            Log.e("concat", "Analysis foreground service could not acquire its lease", failure)
            leases.clear()?.let(job::cancel)
            releaseWake()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val bound = checkNotNull(requested)
        watching = scope.launch {
            job.state.collect { value ->
                if (leases.owner != bound) return@collect
                if (value?.background != true || value.owner != bound) {
                    // Retire only this start. Never adopt the next owner until its
                    // explicit service start is delivered by Android.
                    leases.clear()
                    releaseWake()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                    return@collect
                }
                if (canNotify(this@AnalysisService)) manager.notify(ID, notification(value))
            }
        }
        return START_NOT_STICKY
    }

    private fun releaseWake() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        leases.clear()?.let(concat.analysis::cancel)
        watching?.cancel()
        releaseWake()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        // Cancel only the owner this service accepted, never a queued/new owner.
        leases.clear()?.let(concat.analysis::cancel)
        scope.cancel()
        releaseWake()
        super.onDestroy()
    }

    private fun notification(value: AnalysisProgress?): Notification {
        val open = openIntent(this, value?.jobId, value?.owner?.startsWith("queue-") == true)
        val cancelIntent = Intent(this, AnalysisService::class.java).setAction(CANCEL)
        value?.owner?.let { cancelIntent.putExtra(OWNER, it).setData(Uri.parse("concat://ai-clip/cancel/$it")) }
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
        internal const val OWNER = "analysisOwner"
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
