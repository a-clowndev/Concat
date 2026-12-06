package app.concat.editor.ai.jobs

import app.concat.editor.ui.editor.BatchOptions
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
        q.add(listOf(a, b))
        check(q.jobs.value == listOf(a,b))
        q.move(b.id, -1)
        check(q.claim()?.id == b.id)
        check(q.claim() == null)
        q.progress(b.id, "Transcribing", 0.5f)
        check(q.get(b.id)?.progress == 0.5f)
        q.update(b.id) { it.copy(project = "/projects/b", localFile = "/media/b.mp4") }
        val recovered = ClipJobQueue(file)
        check(recovered.get(b.id)?.status == ClipJobStatus.PAUSED)
        check(recovered.get(b.id)?.project == "/projects/b")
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
        println("AI Clip queue: 18 checks passed (ordering, single claim, durable restart, same configuration, export phase, safe removal)")
    } finally { dir.deleteRecursively() }
}
