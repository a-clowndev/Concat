// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

/**
 * Explicit, single-video URL policy for pinned yt-dlp extractors. No arbitrary
 * webpage or redirector, login token, private-link password, channel/playlist,
 * live path or user-provided command-line option is ever forwarded.
 */
internal object YoutubeMediaLink {
    private val youtubeHosts = setOf("youtu.be", "youtube.com", "www.youtube.com", "m.youtube.com")
    private val vimeoHosts = setOf("vimeo.com", "www.vimeo.com")
    private val dailymotionHosts = setOf("dailymotion.com", "www.dailymotion.com", "dai.ly")
    private val videoId = Regex("[A-Za-z0-9_-]{11}")
    private val vimeoId = Regex("[1-9][0-9]{0,14}")
    private val dailymotionId = Regex("[A-Za-z0-9]{1,20}")

    fun isYoutube(value: String): Boolean =
        runCatching { java.net.URI(value.trim()).host?.lowercase() in youtubeHosts }.getOrDefault(false)

    // Identify candidate web-video URLs by exact host even when their paths are
    // unsupported: the direct-file downloader must not silently try these pages.
    fun isSupported(value: String): Boolean = providerName(value) != null

    fun providerName(value: String): String? = when (runCatching { java.net.URI(value.trim()).host?.lowercase() }.getOrNull()) {
        in youtubeHosts -> "YouTube"
        in vimeoHosts -> "Vimeo"
        in dailymotionHosts -> "Dailymotion"
        else -> null
    }

    fun canonical(value: String): String {
        val uri = DirectMediaDownload.validate(value)
        val host = uri.host.lowercase()
        require(uri.port == -1 || uri.port == 443) { "Use a standard HTTPS video link." }
        val path = uri.rawPath.orEmpty()
        return when (host) {
            in youtubeHosts -> {
                val id = when {
                    host == "youtu.be" -> path.removePrefix("/")
                    path == "/watch" -> {
                        val ids = uri.rawQuery.orEmpty().split('&').filter { it.startsWith("v=") }
                        require(ids.size == 1) { "Paste the link to one YouTube video." }
                        ids.single().removePrefix("v=")
                    }
                    path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
                    else -> ""
                }
                require(videoId.matches(id)) { "Use one YouTube video or Shorts link; channels, live streams and playlists are not supported." }
                "https://www.youtube.com/watch?v=$id"
            }
            in vimeoHosts -> {
                val id = path.removePrefix("/")
                require(vimeoId.matches(id) && uri.rawQuery == null) { "Use a single public Vimeo video link (without password or access token)." }
                "https://vimeo.com/$id"
            }
            in dailymotionHosts -> {
                val id = when {
                    host == "dai.ly" -> path.removePrefix("/")
                    path.startsWith("/video/") -> path.removePrefix("/video/")
                    else -> ""
                }
                require(dailymotionId.matches(id) && uri.rawQuery == null) { "Use a single public Dailymotion video link (without access token)." }
                "https://www.dailymotion.com/video/$id"
            }
            else -> error("Use a valid supported single-video link.")
        }
    }
}
