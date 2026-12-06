// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AnalysisProgress(val owner: String, val stage: String, val progress: Float,
    val jobId: String? = null, val jobName: String? = null, val waiting: Int = 0,
    val background: Boolean = true, val stopping: Boolean = false)

/** A single, process-wide foreground analysis lease. Never close a live native source session. */
class AnalysisForeground(private val context: Context) {
    private val mutable = MutableStateFlow<AnalysisProgress?>(null)
    val state = mutable.asStateFlow()
    private var cancelAction: (() -> Unit)? = null

    @Synchronized fun begin(owner: String, cancel: () -> Unit): Boolean {
        if (mutable.value != null) return false
        mutable.value = AnalysisProgress(owner, "Preparing Auto Clip", 0f)
        cancelAction = cancel
        return try {
            ContextCompat.startForegroundService(context, Intent(context, AnalysisService::class.java).putExtra(AnalysisService.OWNER, owner))
            true
        } catch (_: Exception) {
            mutable.value = null; cancelAction = null
            false
        }
    }

    /** A short visible preview serializes with analysis/export without starting
     * a background service. The UI owner must cancel and finish in finally. */
    @Synchronized fun beginPreview(owner: String, cancel: () -> Unit): Boolean {
        if (mutable.value != null) return false
        mutable.value = AnalysisProgress(owner, "Preparing preview", 0f, background = false)
        cancelAction = cancel
        return true
    }

    @Synchronized fun update(owner: String, stage: String, progress: Float) {
        if (mutable.value?.owner == owner && mutable.value?.stopping == false) mutable.value =
            mutable.value!!.copy(stage = stage, progress = progress.coerceIn(0f, 1f))
    }

    @Synchronized fun describe(owner: String, jobId: String?, jobName: String?, waiting: Int) {
        val current = mutable.value ?: return
        if (current.owner == owner) mutable.value = current.copy(jobId = jobId, jobName = jobName, waiting = waiting,
            stopping = current.stopping && current.jobId == jobId)
    }

    @Synchronized fun stopping(owner: String, stage: String) {
        if (mutable.value?.owner == owner) mutable.value = mutable.value!!.copy(stage = stage, stopping = true)
    }

    @Synchronized fun finish(owner: String) {
        if (mutable.value?.owner == owner) {
            mutable.value = null
            cancelAction = null
        }
    }

    fun cancel(owner: String? = null) {
        val action = synchronized(this) { cancelAction.takeIf { owner == null || mutable.value?.owner == owner } }
        action?.invoke()
    }
}
