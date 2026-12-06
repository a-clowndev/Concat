// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AnalysisProgress(val owner: String, val stage: String, val progress: Float)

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
            ContextCompat.startForegroundService(context, Intent(context, AnalysisService::class.java))
            true
        } catch (_: Exception) {
            mutable.value = null; cancelAction = null
            false
        }
    }

    @Synchronized fun update(owner: String, stage: String, progress: Float) {
        if (mutable.value?.owner == owner) mutable.value =
            AnalysisProgress(owner, stage, progress.coerceIn(0f, 1f))
    }

    @Synchronized fun finish(owner: String) {
        if (mutable.value?.owner == owner) {
            mutable.value = null
            cancelAction = null
        }
    }

    fun cancel() {
        val action = synchronized(this) { cancelAction }
        action?.invoke()
    }
}
