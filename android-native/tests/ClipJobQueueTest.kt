package app.concat.editor.ai.jobs

import app.concat.editor.ui.editor.*
import java.nio.file.Files

fun main() {
    val dir = Files.createTempDirectory("concat-queue-test").toFile()
    try {
        val file = dir.resolve("queue.properties")
        val q = ClipJobQueue(file)
        val config = ClipJobConfig("base-q5_1", "id", 45.0, 3, true, "{route}", "{moments}",
            BatchOptions(true, true, "concat.highlight", "bottom", true, "", true, aspect = "portrait", resolution = 1080))
        val a = ClipQueueJob(ClipJobInput(ClipInputKind.GALLERY, "content://fixture/a", "A"), config)
        val b = ClipQueueJob(ClipJobInput(ClipInputKind.LINK, "https://fixture.example/b.mp4", "B"), config)
        val varied = ClipSourceOverride(30.0, 5, false, "{custom rank}", config.render.copy(background = "blur").forTemplate())
        val snapshots = snapshotClipJobs(listOf(a.input, a.input, b.input), config, mapOf(b.input.value to varied))
        check(snapshots.size == 2 && snapshots.first().config == config)
        check(snapshots.last().config.count == 5 && snapshots.last().config.target == 30.0 && !snapshots.last().config.automatic)
        check(snapshots.last().config.momentPlan == "{custom rank}" && snapshots.last().config.render.background == "blur")
        check(snapshots.last().config.transcriptPlan == config.transcriptPlan && snapshots.last().config.localModel == config.localModel)
        val splitConfig = config.copy(render = config.render.copy(podcast = PodcastSplit("/camera-a.mp4", 0.1)))
        val otherCamera = varied.copy(render = varied.render.copy(podcast = PodcastSplit("/camera-b.mp4", -0.2)))
        val splitSnapshots = snapshotClipJobs(listOf(a.input, b.input), splitConfig, mapOf(b.input.value to otherCamera))
        check(splitSnapshots.first().config.render.podcast == splitConfig.render.podcast)
        check(splitSnapshots.last().config.render.podcast == otherCamera.render.podcast)
        check(runCatching { snapshotClipJobs(listOf(a.input), config.copy(render = config.render.copy(podcast = PodcastSplit())), emptyMap()) }.isFailure)
        // Native editor jobs are independent review IDs and persist the exact selected
        // source window (not merely the first video in the project).
        val snapshot = AutoClipSource("timeline", "chosen-second-clip", "media", "track", 7.25, 42.5, "media/video.mp4", 100.0)
        val editorJob = projectClipJob("/projects/existing", "Existing video", snapshot, "/projects/existing/media/video.mp4",
            config.copy(automatic = false))
        val editorQ = ClipJobQueue(dir.resolve("editor-queue.properties"))
        editorQ.add(listOf(editorJob))
        check(editorQ.claim()?.sourceSnapshot == snapshot)
        val restartedEditorQ = ClipJobQueue(dir.resolve("editor-queue.properties"))
        val pausedEditorJob = requireNotNull(restartedEditorQ.get(editorJob.id))
        check(pausedEditorJob.status == ClipJobStatus.PAUSED && pausedEditorJob.reviewId == editorJob.reviewId)
        check(pausedEditorJob.sourceSnapshot == snapshot && pausedEditorJob.localFile == editorJob.localFile)
        val seeded = seedProjectReview(pausedEditorJob)
        check(seeded.source == snapshot && seeded.analysisId == editorJob.reviewId && seeded.automatic == null)
        check(seeded.language == config.language && seeded.target == config.target && seeded.jobOptions == editorJob.config.render)
        val secondAnalysis = projectClipJob(editorJob.project, "Another", snapshot, editorJob.localFile, config)
        check(secondAnalysis.reviewId != editorJob.reviewId && seedProjectReview(secondAnalysis).automatic != null)
        check(runCatching { restartedEditorQ.update(editorJob.id) { it.copy(reviewId = secondAnalysis.reviewId) } }.isFailure)
        restartedEditorQ.requeue(editorJob.id)
        check(restartedEditorQ.claim()?.reviewId == editorJob.reviewId)
        q.add(listOf(a, b))
        check(q.jobs.value == listOf(a,b))
        q.move(b.id, -1)
        check(q.claim()?.id == b.id)
        check(q.claim() == null)
        q.progress(b.id, "Transcribing", 0.5f)
        check(q.get(b.id)?.progress == 0.5f)
        q.update(b.id) { it.copy(project = "/projects/b", localFile = "/media/b.mp4") }
        val pinned = java.util.UUID.randomUUID().toString()
        q.pinReview(b.id, pinned)
        check(runCatching { q.pinReview(b.id, java.util.UUID.randomUUID().toString()) }.isFailure)
        val recovered = ClipJobQueue(file)
        check(recovered.get(b.id)?.status == ClipJobStatus.PAUSED)
        check(recovered.get(b.id)?.project == "/projects/b")
        check(recovered.get(b.id)?.reviewId == pinned)
        check(recovered.get(b.id)?.config == config)
        recovered.requeue(b.id)
        check(recovered.claim()?.id == b.id)
        recovered.update(b.id) { it.copy(status = ClipJobStatus.REVIEW) }
        check(recovered.enqueueRender(b.id).phase == ClipJobPhase.RENDER)
        check(recovered.claim()?.id == b.id)
        check(runCatching { recovered.remove(b.id) }.isFailure)
        recovered.update(b.id) { it.copy(status = ClipJobStatus.COMPLETE) }
        check(recovered.claim()?.id == a.id)
        recovered.update(a.id) { it.copy(status = ClipJobStatus.CANCELLED) }
        recovered.remove(a.id)
        check(ClipJobQueue(file).jobs.value.single().id == b.id)
        check(dir.resolve("queue.properties.bak").isFile)
        file.writeText("corrupted")
        val fallback = ClipJobQueue(file)
        check(fallback.recoveredFromBackup)
        check(fallback.get(b.id)?.status == ClipJobStatus.COMPLETE)
        check(dir.listFiles()!!.any { it.name.startsWith("queue.properties.corrupt-") })
        check(ClipJobQueue(file).get(b.id)?.config == config)
        // Stopping retains the single active ownership until worker teardown;
        // reopening a file with STOPPING must never claim a second job.
        val stoppingFile = dir.resolve("stopping.properties")
        val stopping = ClipJobQueue(stoppingFile)
        stopping.add(listOf(a,b))
        stopping.claim()
        stopping.progress(a.id, "Ranking", .4f, ClipJobStep.MOMENTS)
        stopping.update(a.id) { it.copy(project = "/p", localFile = "/source.mp4", notice = "first hour only") }
        stopping.stopping(a.id)
        check(stopping.get(a.id)?.status == ClipJobStatus.STOPPING)
        check(stopping.claim() == null)
        check(runCatching { stopping.remove(a.id) }.isFailure)
        stopping.progress(a.id, "Ignored while stopping", .8f, ClipJobStep.EXPORT)
        check(stopping.get(a.id)?.progress == .4f && stopping.get(a.id)?.step == ClipJobStep.MOMENTS)
        val restoredStopping = ClipJobQueue(stoppingFile)
        check(restoredStopping.get(a.id)?.status == ClipJobStatus.PAUSED)
        check(restoredStopping.get(a.id)?.notice == "first hour only")
        val reroute = restoredStopping.reconfigure(a.id, config.transcriptPlan, "{new rank}")
        check(reroute.id == a.id && reroute.project == "/p" && reroute.localFile == "/source.mp4")
        check(reroute.config.momentPlan == "{new rank}" && reroute.refreshPlans && reroute.status == ClipJobStatus.WAITING)
        check(ClipJobQueue(stoppingFile).get(a.id) == reroute)
        val source = AutoClipSource("timeline", "clip", "media", "track", 0.0, 600.0, "/source.mp4", 3700.0)
        val line = SpeechLine(0.0, 20.0, "fixture")
        val moment = MomentCandidate(0.0, 20.0, "fixture", 80)
        val output = MomentOutput(moment.id, 0.0, 20.0, "/output", "content://media/1")
        val analysis = AutoClipState(source = source, lines = listOf(line), candidates = listOf(moment),
            selected = setOf(moment.id), trims = mapOf(moment.id to MomentTrim(1.0, 19.0)),
            drafts = mapOf(moment.id to MomentDraft("old title", mapOf(CaptionEditKey(0, -1) to "corrected text"))),
            speechModel = config.localModel,
            transcriptPlanJson = config.transcriptPlan, momentPlanJson = config.momentPlan,
            resumeToken = "retained-token", outputs = listOf(output))
        val revisedRank = refreshQueueReview(analysis, reroute.config)
        check(revisedRank.source == source && revisedRank.lines == listOf(line) && revisedRank.resumeToken == "retained-token")
        check(revisedRank.outputs == listOf(output) && revisedRank.candidates == analysis.candidates &&
            revisedRank.selected == analysis.selected && revisedRank.trims == analysis.trims &&
            revisedRank.drafts == analysis.drafts && revisedRank.needsRanking && revisedRank.automatic != null)
        check(refreshQueueReview(revisedRank, reroute.config) == revisedRank)
        // Duration-only retry preserves downloaded footage, usable ASR and output receipts.
        val durationOnly = refreshQueueReview(analysis.copy(target = config.target, limit = config.count), config.copy(target = 15.0, count = 2))
        check(durationOnly.target == 15.0 && durationOnly.limit == 2 && durationOnly.automatic?.target == 15.0)
        check(durationOnly.lines == analysis.lines && durationOnly.resumeToken == "retained-token" &&
            durationOnly.outputs == analysis.outputs && durationOnly.candidates == analysis.candidates &&
            durationOnly.drafts == analysis.drafts && durationOnly.needsRanking)
        check(refreshQueueReview(durationOnly, config.copy(target = 15.0, count = 2)) == durationOnly)
        val durationQueue = ClipJobQueue(dir.resolve("duration-retry.properties"))
        durationQueue.add(listOf(a.copy(project = "/p", localFile = "/source.mp4")))
        durationQueue.claim()
        durationQueue.update(a.id) { it.copy(status = ClipJobStatus.FAILED, step = ClipJobStep.MOMENTS) }
        val shortened = durationQueue.reconfigure(a.id, config.transcriptPlan, config.momentPlan, target = 15.0, count = 2)
        check(shortened.config.target == 15.0 && shortened.config.count == 2 && shortened.project == "/p" && shortened.localFile == "/source.mp4")
        check(ClipJobQueue(dir.resolve("duration-retry.properties")).get(a.id) == shortened)
        val revisedSpeech = refreshQueueReview(analysis, reroute.config.copy(transcriptPlan = "{new speech}"))
        check(revisedSpeech.source == source && revisedSpeech.lines.isEmpty() && revisedSpeech.resumeToken != "retained-token")
        check(revisedSpeech.outputs == listOf(output) && revisedSpeech.trims == analysis.trims)
        check(revisedSpeech.drafts.getValue(moment.id).title == "old title" &&
            revisedSpeech.drafts.getValue(moment.id).corrections.isEmpty())
        check(refreshQueueReview(revisedSpeech, reroute.config.copy(transcriptPlan = "{new speech}")) == revisedSpeech)
        check(runCatching { refreshQueueReview(analysis.copy(batch = PendingBatch(listOf(moment.id), config.render)), reroute.config) }.isFailure)
        // Old versions began long-video fallback at 600s; a finished small-model
        // transcript must remain reusable even if the default policy is now 480s.
        val older = analysis.copy(speechModel = "small-q5_1")
        val olderConfig = reroute.config.copy(localModel = "small-q5_1", longVideoBase = true)
        check(refreshQueueReview(older, olderConfig).lines == listOf(line))
        check(refreshQueueReview(older, olderConfig).speechModel == "small-q5_1")
        check(clipQueueAnalysisSeconds(4 * 3600.0, 30.0) == 3600.0)
        check(clipQueueAnalysisSeconds(3600.1, 30000.0 / 1001.0) <= 3600.0)
        check(clipQueueAnalysisSeconds(29.95, 30.0) == 898.0 / 30)
        check(runCatching { clipQueueAnalysisSeconds(Double.NaN, 30.0) }.isFailure)
        check(recommendedClipModel(8_000_000_000, false) == "small-q5_1")
        check(recommendedClipModel(4_000_000_000, false) == "base-q5_1")
        check(recommendedClipModel(2_000_000_000, false) == "tiny-q5_1")
        check(recommendedClipModel(8_000_000_000, true) == "tiny-q5_1")
        println("AI Clip queue: base checks plus editor job snapshot, pinned review and restart passed (ordering, STOPPING, exclusive claim, plan revision, checkpoint reuse, source window, RAM model)")
    } finally { dir.deleteRecursively() }
}
