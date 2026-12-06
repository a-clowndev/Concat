// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

/** Restrict the resolver to one public YouTube video; never pass arbitrary sites or options. */
internal object YoutubeMediaLink {
    private val hosts = setOf("youtu.be", "youtube.com", "www.youtube.com", "m.youtube.com")
    private val videoId = Regex("[A-Za-z0-9_-]{11}")

    fun isYoutube(value: String): Boolean =
        runCatching { java.net.URI(value.trim()).host?.lowercase() in hosts }.getOrDefault(false)

    fun canonical(value: String): String {
        val uri = DirectMediaDownload.validate(value)
        val host = uri.host.lowercase()
        require(host in hosts && (uri.port == -1 || uri.port == 443)) { "Use a valid YouTube video link." }
        val path = uri.rawPath.orEmpty()
        val id = when {
            host == "youtu.be" -> path.removePrefix("/")
            path == "/watch" -> {
                val ids = uri.rawQuery.orEmpty().split('&').filter { it.startsWith("v=") }
                require(ids.size == 1) { "Paste the link to a single YouTube video." }
                ids.single().removePrefix("v=")
            }
            path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
            else -> ""
        }
        require(videoId.matches(id)) { "Use a single YouTube video or Shorts link; channels, live streams and playlists are not supported." }
        return "https://www.youtube.com/watch?v=$id"
    }
}
