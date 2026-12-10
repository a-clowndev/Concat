package app.concat.editor.ui.editor

import java.nio.file.Files

fun main() {
    val source = AutoClipSource("timeline", "original", "media", "track", 5.0, 90.0, "video.mp4", 100.0)
    val first = MomentCandidate(1.0, 21.0, "Kenapa? Ini jawaban.", 99, "Kenapa?", "1 hook cue", cutMiddle = 5.0 to 8.0, hookReorder = 9.0 to 11.0)
    val second = MomentCandidate(40.0, 61.0, "Next moment", 60)
    val trim = MomentTrim(3.0, 15.0)
    val plan = planMomentAppend(source, 30.0, 100.0, listOf(second, first), mapOf(first.id to trim))
    check(plan == listOf(PlannedMoment(first.id, 8.0, 12.0, 100.0), PlannedMoment(second.id, 45.0, 21.0, 112.0)))
    check(first.id == first.copy(score = 60, title = "reranked").id)
    check(runCatching { first.withTrim(MomentTrim(0.0, 15.0)) }.isFailure)
    check(runCatching { planMomentAppend(source, 30.0, 100.0, listOf(first, first), emptyMap()) }.isFailure)
    check(runCatching { planMomentAppend(source, 30.0, 100.0, listOf(first), mapOf(first.id to MomentTrim(3.0, 3.001))) }.isFailure)
    val overlap = mapOf(first.id to MomentTrim(3.0, 45.0))
    check(runCatching { planMomentAppend(source, 30.0, 0.0, listOf(first, second), overlap) }.isFailure)
    val independent = listOf(first, second).map { planSeparateMoment(source, 30.0, it, overlap[it.id]) }
    check(independent.map { it.sourceStart to it.duration } == listOf(8.0 to 42.0, 45.0 to 21.0))
    check(independent.all { it.timelineStart == 0.0 })
    val preview = momentPreviewRange(source, first, trim, 30.0, 10.0)
    check(kotlin.math.abs(preview.first - 13.0) < 1e-6 && kotlin.math.abs(preview.second - (25 - 1.0/30)) < 1e-6)
    // Independent playback references the source window, not its position in a timeline.
    check(reviewPlaybackBounds(source, first, trim) == (8000 to 20000))
    check(reviewPlaybackBounds(source, first, null) == (6000 to 26000))
    check(runCatching { reviewPlaybackBounds(source, first, MomentTrim(5.0, 5.0)) }.isFailure)
    val plain = plainClipOptions()
    check(!plain.captions && !plain.title && !plain.progress && !plain.hookZoom && !plain.zoom && !plain.autoEmoji)
    check(plain.aspect == "source" && plain.fps == 0 && plain.sourceVolume == 100 && plain.nativeTemplate == null && plain.podcast == null)
    check(plain.assets.isEmpty() && !plain.stockBroll && plain.watermark.isEmpty())
    check(editorialChoices(first, null, false) == setOf("none", "cut", "hook"))
    check(editorialChoices(first, MomentTrim(6.0, 15.0), false) == setOf("none", "hook"))
    check(editorialChoices(first, trim, true) == setOf("none"))
    val existing = mapOf(first.id to MomentDraft(title = "First", editChoice = "cut"), second.id to MomentDraft(title = "Second"))
    val styled = plain.copy(captions = true, brollPaths = listOf("/local.mp4"), stockBroll = true)
    val single = quickEditDrafts(existing, setOf(second.id), first.id, styled, false, "hook")
    check(single[second.id] == existing[second.id] && single[first.id]?.title == "First" && single[first.id]?.editChoice == "hook")
    check(single[first.id]?.renderOverride?.captions == true && single[first.id]?.renderOverride?.assets?.isEmpty() == true && single[first.id]?.renderOverride?.stockBroll == false)
    val all = quickEditDrafts(existing, setOf(second.id), first.id, styled, true, "hook")
    check(all[second.id]?.renderOverride?.captions == true && all[second.id]?.title == "Second" && all[second.id]?.editChoice == "none")
    // Original, unrelated-media and old matching-source clips do not count.
    val original = ReviewClip("original", "media", "track", 5.0, 90.0, 10.0)
    val unrelated = ReviewClip("other", "else", "track", 8.0, 12.0, 100.0)
    val actual = plan.mapIndexed { i, p ->
        ReviewClip("clip$i", "media", "track", p.sourceStart, p.duration, p.timelineStart)
    }
    check(recoverMomentAppend(source, plan, listOf(original, unrelated)) == AppendRecovery.NotApplied)
    check(recoverMomentAppend(source, plan, listOf(original) + actual.take(1)) == AppendRecovery.Ambiguous)
    check(recoverMomentAppend(source, plan, listOf(original) + actual + actual.first().copy(id = "duplicate")) == AppendRecovery.Ambiguous)
    val recovered = recoverMomentAppend(source, plan, listOf(original, unrelated) + actual) as AppendRecovery.Applied
    check(recovered.receipts == mapOf(first.id to "clip0", second.id to "clip1"))
    val state = AutoClipState(source, lines = listOf(SpeechLine(0.0, 2.0, "Bahasa Indonesia — café")),
        candidates = listOf(first, second), trims = mapOf(first.id to trim),
        receipts = recovered.receipts, pending = plan, target = 90.0, limit = 6)
    check(state.added(first, setOf("clip0", "clip1")))
    check(!state.added(first, setOf("clip1"))) // native Undo/deletion
    check(state.added(first.copy(score = 60), setOf("clip0"))) // redo/rerank
    // Moving a trim past another moment must not swap stable source IDs.
    for (fps in listOf(24.0, 25.0, 30.0, 30000.0 / 1001, 60.0)) {
        val moved = mapOf(first.id to MomentTrim(70.0, 80.0), second.id to MomentTrim(30.0, 40.0))
        val reordered = planMomentAppend(source, fps, 0.0, listOf(first, second), moved)
        for (moment in listOf(first, second)) {
            val single = planMomentAppend(source, fps, 0.0, listOf(moment), moved).single()
            val multi = reordered.single { it.id == moment.id }
            check(multi.sourceStart == single.sourceStart && multi.duration == single.duration)
        }
    }
    val edit = MomentCandidate(10.0, 20.0, "editorial", 99, cutMiddle = 12.0 to 15.0)
    check("cut" in editorialChoices(edit, MomentTrim(10.0, 20.0), false, source, 30.0))
    check("cut" !in editorialChoices(edit, MomentTrim(11.99, 20.0), false, source, 30.0))
    check("cut" !in editorialChoices(edit, null, false, source, null))
    val dir = Files.createTempDirectory("auto-clip-review").toFile()
    try {
        val file = dir.resolve("review.properties")
        val store = AutoClipReviewStore(file)
        check(store.load() == AutoClipState())
        store.save(state.copy(running = true, stage = "Adding moments", error = "transient"))
        check(store.load() == state) // no ghost in-progress job after restart
        val enhanced = state.copy(pending = emptyList(), trims = emptyMap(),
            lines = listOf(SpeechLine(0.0, 2.0, "two words", listOf(
                TimedSpeechWord(0.0, 0.9, "two"), TimedSpeechWord(1.0, 2.0, "words", true)))),
            outputs = listOf(MomentOutput(first.id, 8.0, 12.0, "/separate/project", "content://media/item")))
        store.save(enhanced)
        check(store.load() == enhanced)
        val options = BatchOptions(true, true, "concat.highlight", "bottom", true, "demo", true,
            "/broll.mp4", progress = true, emoji = "✨", fade = true)
        check(options.fingerprint() == options.copy(export = false).fingerprint())
        check(options.fingerprint() != options.copy(watermark = "other").fingerprint())
        val pending = PendingBatch(listOf(first.id, second.id), options)
        check(runCatching { PendingBatch(listOf(first.id, first.id), options) }.isFailure)
        val batch = enhanced.copy(batch = pending, outputs = enhanced.outputs.map { it.copy(config = options.fingerprint()) })
        store.save(batch.copy(running = true))
        check(store.load() == batch)
        val partial = batch.copy(needsRanking = true,
            batch = pending.record(first.id, null).record(second.id, "Output storage unavailable"),
            outputs = batch.outputs.map { it.copy(publishedSettings = "720:30:Higher") })
        store.save(partial)
        check(store.load() == partial)
        check(requireNotNull(store.load().batch).record(second.id, null).completed == setOf(first.id, second.id))
        val automatic = enhanced.copy(automatic = AutomaticPipeline(45.0, 6))
        store.save(automatic)
        check(store.load() == automatic)
        check(runCatching { AutomaticPipeline(30.0, 7) }.isFailure)
        check(AutomaticPipeline(30.0, 5).count == 5)
        val rich = options.copy(aspect = "portrait", reframe = "face", resolution = 1080, quality = "Higher",
            autoEmoji = true, hookZoom = true, brollPaths = listOf("/a.mp4", "/b.jpg"), autoBroll = true, brollTransition = true, stockBroll = true)
        val shortSpeech = listOf(SpeechLine(1.0, 13.0, "Ini video pendek"))
        check(findMoments(shortSpeech, 15.0, 45.0).isEmpty())
        check(findMoments(shortSpeech, 15.0, 15.0).isNotEmpty())
        check(noMomentsMessage(shortSpeech, 15.0, 45.0, 0, 0, 0, true).contains("12.0s"))
        check(noMomentsMessage(listOf(SpeechLine(0.0, 40.0, "long speech")), 60.0, 45.0, 0, 0, 85, true).contains("85"))
        check(noMomentsMessage(emptyList(), 40.0, 30.0, 0, 0, 0, true).contains("No usable speech"))
        val nativePlan = NativeTemplatePlan("/templates/duet", "Duet", "a".repeat(64), listOf(
            NativeSlotBinding("primary", "Speaker", "video", 5.0, "primary"),
            NativeSlotBinding("angle", "Guest", "video", 5.0, "camera", "/guest.mp4", 1.0),
            NativeSlotBinding("logo", "Logo", "image", 5.0, "asset", "/logo.png")))
        val native = rich.copy(nativeTemplate = nativePlan)
        check(native.layoutReady && native.managedAssets.containsAll(listOf("/guest.mp4", "/logo.png")))
        check(native.fingerprint() != rich.fingerprint())
        check(!native.forTemplate().layoutReady && native.forTemplate().managedAssets.isEmpty())
        check(native.applyTemplate(native.forTemplate()).nativeTemplate == nativePlan)
        val split = rich.copy(podcast = PodcastSplit("/guest.mp4", -0.5))
        check(split.layoutReady && !split.forTemplate().layoutReady)
        check(split.fingerprint() != split.copy(podcast = PodcastSplit("/guest.mp4", 0.0)).fingerprint())
        for (layout in listOf(native, split)) {
            val props = java.util.Properties()
            layout.write(props, "layout")
            check(readBatchOptions(props, "layout") == layout)
            val snapshot = enhanced.copy(jobOptions = layout)
            store.save(snapshot)
            check(store.load() == snapshot)
        }
        check(templateSourceStart(10.0, 8.0, 3.0, 2.0, 4.0, -1.0, 30.0, 30.0) == 10.0)
        check(runCatching { templateSourceStart(10.0, 4.0, 3.0, 2.0, 4.0, 0.0, 30.0, 30.0) }.isFailure)
        check(runCatching { templateSourceStart(10.0, 8.0, 2.0, 2.0, 4.0, -20.0, 30.0, 30.0) }.isFailure)
        check(stackedCameraScale(1080, 1920, 1080, 1920) == 0.5)
        check(stackedCameraScale(1920, 1080, 1080, 1920) == 1.0)
        val editorial = PlannedMoment(first.id, 6.0, 20.0, 0.0)
        check(editorialSlices(editorial, 5.0, 30.0, first, "cut") == listOf(6.0 to 4.0, 13.0 to 13.0))
        check(editorialSlices(editorial, 5.0, 30.0, first, "hook") == listOf(14.0 to 2.0, 6.0 to 8.0, 16.0 to 10.0))
        check(runCatching { editorialSlices(editorial.copy(sourceStart = 15.0, duration = 10.0), 5.0, 30.0, first, "hook") }.isFailure)
        val stitched = editorialCaptionWindow(listOf(SpeechLine(9.0,11.0,"hook"),SpeechLine(1.0,3.0,"intro")).sortedBy { it.start },
            editorialSlices(editorial, 5.0, 30.0, first, "hook"), 5.0)
        check(stitched.map { it.text } == listOf("hook","intro") && stitched.map { it.start } == listOf(0.0,2.0))
        val recipe = rich.copy(background = "color", backgroundColor = "#102438", sourceVolume = 50).forTemplate()
        check(recipe.assets.isEmpty() && !recipe.stockBroll)
        check(rich.applyTemplate(recipe).assets == rich.assets && rich.applyTemplate(recipe).stockBroll)
        check(rich.withQuickStyle(recipe).sourceVolume == 50 && rich.withQuickStyle(recipe).assets == rich.assets)
        check(rich.fingerprint() != rich.withQuickStyle(recipe).fingerprint())
        val draft = MomentDraft("Edited title", mapOf(CaptionEditKey(0, 0) to "Dua", CaptionEditKey(0, 1) to ""), recipe, "hook")
        val restored = enhanced.copy(trims = mapOf(first.id to MomentTrim(0.0, 25.0)),
            transcriptPlanJson = "route snapshot", momentPlanJson = "rank snapshot", jobOptions = rich,
            selected = setOf(second.id), drafts = mapOf(first.id to draft),
            automatic = AutomaticPipeline(45.0, 3, rich))
        store.save(restored)
        check(store.load() == restored)
        check(correctedLines(enhanced.lines, draft).single().words.single() == TimedSpeechWord(0.0, 0.9, "Dua"))
        check(outputFingerprint(rich, first, draft) != outputFingerprint(rich, first, draft.copy(title = "Changed")))
        check(outputFingerprint(rich, first, draft) != outputFingerprint(rich, first, draft.copy(corrections = emptyMap())))
        val multi = correctedLines(enhanced.lines, MomentDraft(corrections = mapOf(CaptionEditKey(0, 0) to "dua kata"))).single().words
        check(multi.map { it.text } == listOf("dua", "kata", "words"))
        check(multi[0].start == 0.0 && multi[0].end == multi[1].start && multi[1].end == 0.9 && multi[2].start == 1.0)
        check(multi.all { it.end > it.start })
        check(rich.fingerprint() != rich.copy(stockBroll = false).fingerprint())
        check(captionEditItems(enhanced.lines, 0.0, 2.0, draft).map { it.text } == listOf("Dua", ""))
        check(planMomentAppend(source, 30.0, 0.0, listOf(first), mapOf(first.id to MomentTrim(0.0, 25.0))).single().duration == 25.0)
        check(runCatching { planMomentAppend(source, 30.0, 0.0, listOf(first), mapOf(first.id to MomentTrim(0.0, 91.0))) }.isFailure)
        check(dir.listFiles()!!.map { it.name } == listOf("review.properties"))
        val project = dir.resolve("result").apply { mkdir() }
        val manifest = project.resolve("concat.json").apply { writeText("settings") }
        val doc = project.resolve("project.concat").apply { writeText("original edit") }
        val revision = projectRevision(project)
        val output = enhanced.outputs.single().copy(project = project.absolutePath, publishedRevision = revision)
        check(output.matchesPublishedRevision(projectRevision(project)))
        doc.writeText("corrected edit")
        check(!output.matchesPublishedRevision(projectRevision(project)))
        check(!output.copy(publishedRevision = "").matchesPublishedRevision(revision))
        // A legacy file migrates to its stable analysis record without dropping the review.
        val origin = dir.resolve("origin").apply { mkdirs() }
        val video = origin.resolve("video.mp4").apply { writeText("original source bytes") }
        val identity = SourceAssetIdentity.read(video)
        val copy = dir.resolve("relinked.mp4").apply { writeBytes(video.readBytes()) }
        check(SourceAssetIdentity.read(copy) == identity)
        copy.writeText("wrong source content")
        check(SourceAssetIdentity.read(copy) != identity)
        val legacy = AutoClipReviewStore.forProject(dir, origin.absolutePath)
        val aliasFile = java.io.File(dir.resolve("auto-clip-reviews"),
            java.security.MessageDigest.getInstance("SHA-256").digest(origin.absolutePath.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) } + ".properties")
        AutoClipReviewStore(aliasFile).save(enhanced)
        val migrated = legacy.load()
        check(migrated.analysisId.isNotBlank() && migrated.originProject == origin.absolutePath)
        check(migrated.assetFile() == video)
        legacy.save(migrated.copy(sourceIdentity = identity))
        val independent = AutoClipReviewStore.forAnalysis(dir, migrated.analysisId)
        check(independent.load().sourceIdentity == identity)
        check(java.io.File(aliasFile.parentFile, aliasFile.name + ".legacy").isFile)
        check(runCatching { independent.load().relink(copy) }.isFailure)
        copy.writeBytes(video.readBytes())
        val relocated = independent.load().relink(copy)
        check(relocated.assetFile() == copy && relocated.sourceIdentity == identity)
        independent.save(relocated)
        check(legacy.load().assetFile() == copy)
        check(independent.load().candidates == enhanced.candidates)
        check(independent.load().analysisId == legacy.load().analysisId)
        val beforeRetry = relocated.copy(trims = mapOf(first.id to trim), drafts = mapOf(first.id to draft))
        AutoClipReviewStore.archiveDrafts(dir, beforeRetry)
        AutoClipReviewStore.archiveDrafts(dir, beforeRetry)
        val recoveredDrafts = AutoClipReviewStore.all(dir).map { it.load() }.single { it.archivedDrafts }
        check(recoveredDrafts.analysisId != relocated.analysisId && recoveredDrafts.assetFile() == copy)
        check(recoveredDrafts.trims == beforeRetry.trims && recoveredDrafts.drafts == beforeRetry.drafts)
        check(recoveredDrafts.outputs.isEmpty() && independent.load() == relocated)
        legacy.save(AutoClipState())
        check(legacy.load().source == null && independent.load().candidates == enhanced.candidates)
        check(independent.load().appendable(listOf(first, second), setOf("clip0")) == listOf(second))
        check(independent.load().candidates.size == 2)
        check(runCatching { AutoClipReviewStore.forAnalysis(dir, "../outside") }.isFailure)
        // No output receipt is needed for these migration checks.
        dir.resolve("ai-clip-results").deleteRecursively()
        val archived = AutoClipReviewStore.forProject(dir, "/source/project")
        archived.save(enhanced.copy(outputs = listOf(output)))
        check(archived.load().outputs.single() == output)
        archived.save(AutoClipState())
        check(archived.load().outputs.isEmpty())
        check(ClipOutputHistory(dir.resolve("ai-clip-results")).load().single() == output)
        val refreshed = output.copy(published = "content://media/new", publishedRevision = projectRevision(project))
        archived.save(enhanced.copy(outputs = listOf(refreshed)))
        check(ClipOutputHistory(dir.resolve("ai-clip-results")).load().single() == refreshed)
        // A corrupt independent snapshot must not poison the project pointer.
        val recoveryProject = dir.resolve("recover-project").absolutePath
        val recovery = AutoClipReviewStore.forProject(dir, recoveryProject)
        val badId = java.util.UUID.randomUUID().toString()
        recovery.save(enhanced.copy(analysisId = badId, originProject = recoveryProject))
        val bad = dir.resolve("auto-clip-analyses/$badId.properties")
        bad.writeText("version=999")
        check(runCatching { recovery.load() }.isFailure)
        val replacementId = java.util.UUID.randomUUID().toString()
        recovery.save(enhanced.copy(analysisId = replacementId, originProject = recoveryProject))
        check(recovery.load().analysisId == replacementId)
        check(bad.readText() == "version=999")
        check(dir.resolve("auto-clip-reviews").listFiles().orEmpty().any { ".unreadable-" in it.name })
        dir.resolve("auto-clip-analyses/$replacementId.properties").writeText("version=999")
        recovery.save(AutoClipState())
        check(recovery.load().source == null)
        file.writeText("version=999")
        check(runCatching { store.load() }.isFailure)
        store.save(AutoClipState())
        check(store.load() == AutoClipState() && !file.exists())
    } finally { dir.deleteRecursively() }
    println("Auto Clip review: trim, preview, identity, append recovery, undo/redo, analysis migration, detached review, source fingerprint and disk checks passed")
}
