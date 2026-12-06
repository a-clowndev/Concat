// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Local-only, exact content/model/range cache. No provider data, credentials, or media are cached. */
internal class LocalTranscriptCache(private val root: File) {
    suspend fun key(file: File, source: AutoClipSource, model: String, language: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(("concat-asr-v1|" + model + "|" + language + "|" + source.offset + "|" + source.length + "|").toByteArray())
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val size = input.read(buffer)
                if (size < 0) break
                hash.update(buffer, 0, size)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun entry(key: String): File {
        require(key.matches(Regex("[0-9a-f]{64}")))
        return File(root, "$key.properties")
    }
    @Synchronized fun load(key: String): List<SpeechLine>? = runCatching {
        val file = entry(key)
        AutoClipReviewStore(file).load().lines.takeIf { it.isNotEmpty() }?.also { file.setLastModified(System.currentTimeMillis()) }
    }.getOrNull()
    @Synchronized fun save(key: String, source: AutoClipSource, lines: List<SpeechLine>) {
        if (lines.isEmpty()) return
        root.mkdirs()
        AutoClipReviewStore(entry(key)).save(AutoClipState(source = source, lines = lines))
        var remaining = 128L * 1024 * 1024
        root.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9a-f]{64}\\.properties")) }
            .sortedByDescending { it.lastModified() }.forEachIndexed { index, file ->
                remaining -= file.length()
                if (index >= 12 || remaining < 0) file.delete()
            }
    }
    @Synchronized fun clear() {
        root.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9a-f]{64}\\.properties")) }.forEach { it.delete() }
    }
}
