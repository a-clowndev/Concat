// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.concat.editor.engine.Wakefulness
import app.concat.editor.ui.EngineFailedScreen
import app.concat.editor.ui.editor.EditorScreen
import app.concat.editor.ui.editor.AiClipReviewScreen
import app.concat.editor.ui.projects.ProjectsScreen
import app.concat.editor.ui.projects.AiClipQueueScreen
import app.concat.editor.ui.projects.AiClipJobNotificationDialog
import app.concat.editor.ui.settings.SettingsScreen
import app.concat.editor.ui.settings.AppLanguage
import app.concat.editor.ui.theme.ConcatTheme
import kotlinx.coroutines.launch

/** Three screens: the projects, the editor on one of them, and settings. */
class MainActivity : ComponentActivity() {
    private var incomingQueue by mutableStateOf(false)
    private var incomingLink by mutableStateOf<String?>(null)
    private var incomingJob by mutableStateOf<String?>(null)
    private var incomingDetail by mutableStateOf(false)

    private fun acceptQueueIntent(intent: Intent?) {
        incomingJob = intent?.getStringExtra("aiClipJobId")?.takeIf { it.matches(Regex("[a-f0-9-]{36}")) }
        incomingQueue = intent?.getBooleanExtra("aiClipQueue", false) == true || incomingJob != null
        incomingDetail = incomingJob != null
    }

    private fun acceptShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        // Sharing opens a review prompt; it cannot start a project or a download by itself.
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        val uri = runCatching { app.concat.editor.media.DirectMediaDownload.validate(text) }.getOrNull()
        if (uri != null) incomingLink = uri.toString()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptShare(intent)
        acceptQueueIntent(intent)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pendingAiClipQueue", incomingQueue)
        outState.putString("pendingAiClipJob", incomingJob)
        outState.putBoolean("pendingAiClipDetail", incomingDetail)
        super.onSaveInstanceState(outState)
    }
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        // Light bar icons over the dark theme, whatever the phone's own setting.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) { acceptShare(intent); acceptQueueIntent(intent) }
        else {
            incomingQueue = savedInstanceState.getBoolean("pendingAiClipQueue")
            incomingJob = savedInstanceState.getString("pendingAiClipJob")
            incomingDetail = savedInstanceState.getBoolean("pendingAiClipDetail")
        }
        // For a run driven over adb: --es open <project folder> [--es tool captions|speech]
        val opening = intent.getStringExtra("open")
        val openingTool = intent.getStringExtra("tool")
        val failure = concat.engineFailure
        if (failure != null) {
            setContent { ConcatTheme { EngineFailedScreen(failure) } }
            return
        }
        Smoke.run(concat)
        // The screen stays on while the engine runs a job (#695).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Wakefulness.held.collect { held ->
                    if (held) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }
        setContent {
            ConcatTheme {
                var open by rememberSaveable { mutableStateOf(opening) }
                var tool by rememberSaveable { mutableStateOf(openingTool) }
                // A new editor each time a project opens, even the same one again.
                var session by rememberSaveable { mutableIntStateOf(0) }
                var settings by rememberSaveable { mutableStateOf(false) }
                var queue by rememberSaveable { mutableStateOf(false) }
                var reviewProject by rememberSaveable { mutableStateOf<String?>(null) }
                var reviewId by rememberSaveable { mutableStateOf<String?>(null) }
                var reviewSession by rememberSaveable { mutableIntStateOf(0) }
                val path = open
                val review = reviewProject
                val reviewStateHolder = rememberSaveableStateHolder()
                androidx.compose.runtime.LaunchedEffect(incomingQueue, path, incomingJob) {
                    if (incomingQueue && path == null) {
                        settings = false; queue = true; incomingQueue = false; incomingDetail = false
                    }
                }
                if (path == null && review != null) {
                    val reviewKey = reviewId ?: review
                    reviewStateHolder.SaveableStateProvider(reviewKey) {
                        AiClipReviewScreen(review, reviewId, reviewSession,
                            onBack = { reviewProject = null; reviewId = null },
                            onOpenEditor = { project, startTool ->
                                if (!concat.clipQueue.isLocked(project)) { session += 1; tool = startTool; open = project }
                            })
                    }
                } else if (path == null && settings) {
                    SettingsScreen(onBack = { settings = false })
                } else if (path == null && queue) {
                    AiClipQueueScreen(onBack = { queue = false }, onOpen = { project, startTool ->
                        if (!concat.clipQueue.isLocked(project)) {
                            if (startTool == "review" || startTool?.startsWith("review:") == true) {
                                reviewProject = project
                                reviewId = startTool?.substringAfter(':', "")?.takeIf { it.isNotBlank() }
                                reviewSession += 1
                            } else { session += 1; tool = startTool; open = project }
                        }
                    }, incomingLink = incomingLink, onLinkConsumed = { incomingLink = null },
                        incomingJobId = incomingJob, onJobConsumed = { incomingJob = null })
                } else if (path == null) {
                    ProjectsScreen(
                        onOpen = { project, startTool ->
                            session += 1
                            tool = startTool
                            open = project
                        },
                        onSettings = { settings = true },
                        onQueue = { queue = true },
                        sharedLink = incomingLink,
                        onShareDismissed = { incomingLink = null },
                    )
                } else {
                    EditorScreen(path, session, onClosed = {
                        open = null
                        tool = null
                        if (reviewProject != null) reviewSession += 1
                    }, startTool = tool, incomingLink = incomingLink,
                        onLinkConsumed = { incomingLink = null }, onQueued = { id ->
                            reviewProject = null; reviewId = null
                            settings = false; queue = true; incomingJob = id
                            incomingQueue = false; incomingDetail = false
                        })
                    if (incomingDetail && incomingJob != null) AiClipJobNotificationDialog(
                        requireNotNull(incomingJob), onQueueAfterClose = { incomingDetail = false },
                        onDismiss = { incomingDetail = false; incomingQueue = false; incomingJob = null })
                }
            }
        }
    }
}
