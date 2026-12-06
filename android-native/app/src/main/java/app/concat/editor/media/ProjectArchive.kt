// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import app.concat.editor.api.ConcatApi
import app.concat.editor.api.Commands
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** User-selected native project archive. Never overwrites an installed project or restores credentials. */
internal object ProjectArchive {
    private const val LIMIT = 16L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 12000

    suspend fun backup(api: ConcatApi, project: String, output: OutputStream) {
        val root = File(project).canonicalFile
        val view = api.open(project)
        try {
            api.save(project)
            withContext(Dispatchers.IO) {
                ZipOutputStream(output.buffered()).use { zip ->
                    zip.setLevel(1)
                    var total = 0L
                    var count = 0
                    suspend fun entry(file: File, name: String) {
                        require(file.isFile && file.length() <= LIMIT - total) { "Project archive is too large or a file is missing." }
                        require(++count <= MAX_ENTRIES)
                        zip.putNextEntry(ZipEntry(name))
                        file.inputStream().use { input ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                require(total <= LIMIT) { "Project archive exceeds 16 GB." }
                                zip.write(buffer, 0, n)
                            }
                        }
                        zip.closeEntry()
                    }
                    for (file in root.walkTopDown().filter { it.isFile }) {
                        val relative = file.relativeTo(root).invariantSeparatorsPath
                        require(file.canonicalPath.startsWith(root.path + File.separator)) { "Project contains an external symbolic link." }
                        if (!relative.startsWith("cache/") && !relative.startsWith("archive-media/") && !relative.endsWith(".saving"))
                            entry(file, "project/$relative")
                    }
                    val assets = JSONObject()
                    for ((index, media) in view.media.withIndex()) {
                        if (media.path.isBlank()) continue
                        val file = File(media.path).let { if (it.isAbsolute) it else File(root, media.path) }.canonicalFile
                        require(file.isFile) { "Cannot back up a project with missing media: ${media.name}" }
                        val suffix = file.extension.takeIf { it.matches(Regex("[A-Za-z0-9]{1,10}")) } ?: "media"
                        val relative = "archive-media/$index.$suffix"
                        entry(file, "project/$relative")
                        assets.put(media.id, relative)
                    }
                    zip.putNextEntry(ZipEntry("assets.json"))
                    zip.write(JSONObject().put("version", 1).put("assets", assets).toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        } finally { api.close(project, save = false) }
    }

    suspend fun restore(api: ConcatApi, projects: File, input: InputStream): String {
        val target = File(projects, "Restored-" + UUID.randomUUID().toString())
        check(target.mkdirs())
        var keep = false
        var opened = false
        try {
            val assets = withContext(Dispatchers.IO) {
                var total = 0L
                var count = 0
                var metadata: JSONObject? = null
                val seen = mutableSetOf<String>()
                ZipInputStream(input.buffered()).use { zip ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val entry = zip.nextEntry ?: break
                        require(++count <= MAX_ENTRIES && seen.add(entry.name)) { "Invalid or duplicated archive entry." }
                        if (entry.name == "assets.json") {
                            val bytes = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                val read = zip.read(buffer)
                                if (read < 0) break
                                require(bytes.size() + read <= 1_000_000)
                                bytes.write(buffer, 0, read)
                            }
                            metadata = JSONObject(bytes.toString("UTF-8"))
                        } else {
                            require(entry.name.startsWith("project/") && !entry.name.contains('\\')) { "Invalid archive path." }
                            val relative = entry.name.removePrefix("project/")
                            require(relative.isNotBlank() && relative.split('/').none { it == ".." || it == "." })
                            val file = File(target, relative).canonicalFile
                            require(file.path.startsWith(target.canonicalPath + File.separator)) { "Unsafe archive path." }
                            if (entry.isDirectory) file.mkdirs()
                            else {
                                check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
                                file.outputStream().buffered().use { out ->
                                    val buffer = ByteArray(65536)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = zip.read(buffer)
                                        if (read < 0) break
                                        total += read
                                        require(total <= LIMIT && target.usableSpace > 16L * 1024 * 1024) { "Not enough storage to restore project." }
                                        out.write(buffer, 0, read)
                                    }
                                }
                            }
                        }
                        zip.closeEntry()
                    }
                }
                require(File(target, "concat.json").isFile && File(target, "project.concat").isFile) { "Archive is not a native Concat project." }
                val manifest = requireNotNull(metadata)
                require(manifest.getInt("version") == 1)
                manifest.getJSONObject("assets")
            }
            val view = api.open(target.absolutePath)
            opened = true
            val edits = view.media.filter { it.path.isNotBlank() }.map { media ->
                val relative = assets.getString(media.id)
                require(relative.startsWith("archive-media/"))
                val mediaFile = File(target, relative).canonicalFile
                require(mediaFile.path.startsWith(File(target, "archive-media").canonicalPath + File.separator) && mediaFile.isFile)
                JSONObject().put("op", "updateMediaPath").put("mediaId", media.id).put("newPath", mediaFile.absolutePath)
            }
            if (edits.isNotEmpty()) api.apply(target.absolutePath, Commands.batch(edits))
            api.rename(target.absolutePath, view.name + " (restored)")
            api.save(target.absolutePath)
            api.close(target.absolutePath, save = false)
            opened = false
            keep = true
            return target.absolutePath
        } finally {
            if (opened) runCatching { api.close(target.absolutePath, save = false) }
            if (!keep) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { target.deleteRecursively() }
        }
    }
}
