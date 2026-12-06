package app.concat.editor.ui.editor

import java.nio.file.Files
import java.io.File
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val root = Files.createTempDirectory("asr-cache-test").toFile()
    try {
        val original = File(root, "source.mp4").apply { writeText("test media bytes") }
        val identical = File(root, "copy.mp4").apply { writeBytes(original.readBytes()) }
        val source = AutoClipSource("timeline", "clip", "media", "track", 0.0, 20.0, original.path, 20.0)
        val cache = LocalTranscriptCache(File(root, "cache"))
        val key = cache.key(original, source, "base-q5_1", "id")
        check(key == cache.key(identical, source.copy(path = identical.path), "base-q5_1", "id"))
        check(key != cache.key(original, source, "small-q5_1", "id"))
        check(key != cache.key(original, source, "base-q5_1", "en"))
        check(key != cache.key(original, source.copy(length = 15.0), "base-q5_1", "id"))
        val speech = listOf(SpeechLine(0.0, 1.0, "halo", listOf(TimedSpeechWord(0.0, 1.0, "halo"))))
        check(cache.load(key) == null)
        cache.save(key, source, speech)
        check(cache.load(key) == speech)
        cache.clear()
        check(cache.load(key) == null && original.exists() && identical.exists())
        println("ASR content cache: 7 checks passed")
    } finally { root.deleteRecursively() }
}
