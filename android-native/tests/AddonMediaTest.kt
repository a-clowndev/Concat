package app.concat.editor.media

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val exact = sourceVideoFormat(org.json.JSONObject().put("video", org.json.JSONObject()
        .put("width", 1920).put("height", 1080).put("frameRateFraction", "60000/1001")))
    check(exact == SourceVideoFormat(1920, 1080, 60000, 1001))
    val odd = sourceVideoFormat(org.json.JSONObject().put("video", org.json.JSONObject()
        .put("width", 721).put("height", 1281).put("frameRateFraction", "24/1")))
    check(odd == SourceVideoFormat(722, 1282, 24, 1))
    check(runCatching { sourceVideoFormat(org.json.JSONObject()) }.isFailure)
    println("PASS native source format retains exact rational rate and displayed dimensions")
    check(DirectMediaDownload.validate("https://example.com/path.mp4?sig=123").host == "example.com")
    for (url in listOf("http://example.com/x.mp4", "file:///tmp/x.mp4", "https://key@example.com/x.mp4", "https://example.com/x.mp4#frag")) {
        check(runCatching { DirectMediaDownload.validate(url) }.isFailure)
    }
    val video = "QprPgDnu0xg"
    val canonical = "https://www.youtube.com/watch?v=$video"
    for (url in listOf("https://youtu.be/$video?si=example", canonical, "https://m.youtube.com/shorts/$video",
        "$canonical&list=playlist")) {
        check(YoutubeMediaLink.isYoutube(url) && YoutubeMediaLink.canonical(url) == canonical)
    }
    for (url in listOf("http://youtu.be/$video", "https://youtu.be:999/$video", "https://youtube.com/playlist?list=x",
        "https://youtube.com/live/$video", "https://youtube.com/watch?v=$video&v=second",
        "https://youtube.com.example.com/watch?v=$video", "https://youtu.be/$video/extra",
        "https://user@youtube.com/watch?v=$video")) check(runCatching { YoutubeMediaLink.canonical(url) }.isFailure)
    check(!YoutubeMediaLink.isYoutube("https://youtube.com.example.com/watch?v=$video"))
    val hosted = mapOf(
        "https://vimeo.com/12345" to "https://vimeo.com/12345",
        "https://www.vimeo.com/12345" to "https://vimeo.com/12345",
        "https://dai.ly/xabc123" to "https://www.dailymotion.com/video/xabc123",
        "https://dailymotion.com/video/xabc123" to "https://www.dailymotion.com/video/xabc123"
    )
    for ((url, expected) in hosted) check(YoutubeMediaLink.isSupported(url) && YoutubeMediaLink.canonical(url) == expected)
    for (url in listOf("https://vimeo.com/12345/token", "https://vimeo.com/12345?h=private",
        "https://vimeo.com/channels/123", "https://player.vimeo.com/video/123",
        "https://dailymotion.com/playlist/xabc", "https://dai.ly/xabc?token=private",
        "https://user@dailymotion.com/video/xabc", "https://vimeo.com.example.com/123",
        "http://vimeo.com/123", "https://dailymotion.com:8443/video/xabc")) {
        check(runCatching { YoutubeMediaLink.canonical(url) }.isFailure)
    }
    val uri = DirectMediaDownload.validate("https://example.com/test.mp4")
    check(DirectMediaDownload.extension(uri, "video/mp4; charset=UTF-8") == "mp4")
    check(DirectMediaDownload.extension(uri, "application/octet-stream") == "mp4")
    check(runCatching { DirectMediaDownload.extension(uri, "text/html") }.isFailure)
    check(runCatching { DirectMediaDownload.extension(DirectMediaDownload.validate("https://example.com/list.m3u8"), "application/vnd.apple.mpegurl") }.isFailure)
    val data = ByteArray(65539) { (it % 251).toByte() }
    val out = ByteArrayOutputStream()
    check(DirectMediaDownload.copyBounded(ByteArrayInputStream(data), out, data.size.toLong(), 100000) { _, _ -> } == data.size.toLong())
    check(out.toByteArray().contentEquals(data))
    check(runCatching { DirectMediaDownload.copyBounded(ByteArrayInputStream(data), ByteArrayOutputStream(), -1, 100) { _, _ -> } }.isFailure)
    check(runCatching { DirectMediaDownload.copyBounded(ByteArrayInputStream(data), ByteArrayOutputStream(), data.size.toLong()+1, 100000) { _, _ -> } }.isFailure)
    check(runCatching { DirectMediaDownload.copyBounded(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), -1, 100) { _, _ -> } }.isFailure)
    val stock = PixabayStock.parse("""{"hits":[
       {"id":21,"user":"Example","tags":"forest","pageURL":"https://pixabay.com/videos/forest-21/","duration":4,
        "videos":{"medium":{"url":"https://cdn.pixabay.com/video/forest.mp4"}}},
       {"id":22,"pageURL":"https://example.com","duration":6,"videos":{"medium":{"url":"https://cdn.pixabay.com/video/x.mp4"}}},
       {"id":23,"pageURL":"https://pixabay.com/videos/23/","duration":6,"videos":{"medium":{"url":"https://example.com/x.mp4"}}}
    ]}""")
    check(stock.size == 1 && stock[0].id == 21L && stock[0].author == "Example")
    println("PASS media add-ons: HTTPS policy, file types, bounds, incomplete transfers, allowed web video hosts, Pixabay source validation")
    resumeDownloadTests()
    val match = StockVideo(1, "artist", "coffee, beverage", "https://pixabay.com/videos/coffee", "https://cdn.pixabay.com/coffee.mp4", 8)
    val duplicate = match.copy(id = 2, tags = "coffee cup")
    val irrelevant = match.copy(id = 3, tags = "traffic")
    val short = match.copy(id = 4, duration = 2)
    check(PixabayStock.choose(listOf(irrelevant, short, match), "coffee", 2.4, emptySet()) == match)
    check(PixabayStock.choose(listOf(match, duplicate), "coffee", 2.4, setOf(1L)) == duplicate)
    check(PixabayStock.choose(listOf(irrelevant, short, match), "coffee", 2.4, setOf(1L)) == null)
    println("PASS stock relevance, duration and deduplication")

}

/** Exercise real HTTP responses over loopback, through exactly the production code
 * after HTTPS URI validation. No external endpoint, provider credential or public
 * media needed. Every scenario independently checks what Range headers were sent
 * and that the published file equals the expected bytes, not just a success flag. */
private suspend fun resumeDownloadTests() {
    data class Request(val path: String, val range: String?, val ifRange: String?)
    data class Response(val status: Int, val total: Long, val bytes: ByteArray, val etag: String?,
        val contentRange: String? = null, val location: String? = null)
    val original = ByteArray(128) { (it * 3).toByte() }
    val changed = ByteArray(73) { (it * 7 + 1).toByte() }
    val prefix = 41
    val tag = "\"one\""
    val tag2 = "\"two\""
    val interrupted = Response(200, original.size.toLong(), original.copyOfRange(0, prefix), tag)
    val complete = Response(200, original.size.toLong(), original, tag)
    val changedComplete = Response(200, changed.size.toLong(), changed, tag2)
    val partial = Response(206, (original.size - prefix).toLong(), original.copyOfRange(prefix, original.size), tag,
        "bytes $prefix-${original.lastIndex}/${original.size}")
    val fullUrl = "https://example.invalid/asset.mp4"
    val base = java.nio.file.Files.createTempDirectory("concat-http-resume-").toFile()
    var scen = 0
    suspend fun exercise(responses: List<Response>, expected: ByteArray, expectRange: Boolean = true,
        redirect: Boolean = false, reuseFinal: Boolean = false, finalFullRequest: Boolean = false) {
        val dir = File(base, "scenario-${scen++}")
        val requests = CopyOnWriteArrayList<Request>()
        val next = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                requests += Request(exchange.requestURI.rawPath, exchange.requestHeaders.getFirst("Range"),
                    exchange.requestHeaders.getFirst("If-Range"))
                val r = responses.getOrNull(next.getAndIncrement())
                if (r == null) {
                    exchange.sendResponseHeaders(500, -1)
                } else {
                    exchange.responseHeaders.add("Connection", "close")
                    exchange.responseHeaders.add("Content-Type", "video/mp4")
                    r.etag?.let { exchange.responseHeaders.add("ETag", it) }
                    r.contentRange?.let { exchange.responseHeaders.add("Content-Range", it) }
                    r.location?.let { exchange.responseHeaders.add("Location", it) }
                    exchange.sendResponseHeaders(r.status, r.total)
                    if (r.bytes.isNotEmpty()) exchange.responseBody.write(r.bytes)
                }
            } finally {
                // Deliberately short response: the client must not publish it.
                exchange.close()
            }
        }
        server.start()
        try {
            val open = { uri: URI ->
                URL("http://127.0.0.1:${server.address.port}${uri.rawPath}").openConnection() as HttpURLConnection
            }
            fun transferCount() = requests.size
            check(runCatching {
                DirectMediaDownload.downloadWithConnection(fullUrl, dir, true, open) { _, _ -> }
            }.isFailure)
            check(dir.listFiles().orEmpty().none { it.isFile && it.extension == "mp4" })
            val progress = mutableListOf<Long>()
            val file = DirectMediaDownload.downloadWithConnection(fullUrl, dir, true, open) { copied, _ -> progress += copied }
            check(file.readBytes().contentEquals(expected))
            check(transferCount() == responses.size)
            val resumed = requests[if (redirect) 3 else 1]
            check(if (expectRange) resumed.range == "bytes=$prefix-" && resumed.ifRange == tag
                else resumed.range == null && resumed.ifRange == null)
            if (expectRange && responses.last().status == 206) check(progress.first() == prefix.toLong())
            if (finalFullRequest) check(requests.last().range == null && requests.last().ifRange == null)
            if (redirect) check(requests[2].path == "/asset.mp4" && requests[2].range == null && resumed.path == "/cdn.mp4")
            check(dir.walkTopDown().none { it.name == "body.part" })
            if (reuseFinal) {
                val noNetworkBefore = transferCount()
                val again = DirectMediaDownload.downloadWithConnection(fullUrl, dir, true, open) { _, _ -> }
                check(again == file && transferCount() == noNetworkBefore)
            }
        } finally {
            server.stop(0)
        }
    }
    try {
        // A valid partial is preserved and resumes exactly from its byte count.
        exercise(listOf(interrupted, partial), original, reuseFinal = true)
        // If-Range can legitimately fall back to an entirely new response.
        exercise(listOf(interrupted, changedComplete), changed)
        // Invalid or differently versioned 206 must never append; one full restart.
        exercise(listOf(interrupted, partial.copy(contentRange = "bytes 0-86/128"), changedComplete), changed,
            finalFullRequest = true)
        exercise(listOf(interrupted, partial.copy(etag = tag2), changedComplete), changed, finalFullRequest = true)
        exercise(listOf(interrupted, Response(416, -1, byteArrayOf(), tag, "bytes */128"), complete), original,
            finalFullRequest = true)
        // Weak validators and unknown entities cannot safely use byte append.
        exercise(listOf(interrupted.copy(etag = "W/$tag"), complete), original, expectRange = false)
        // Range header follows the validated entity, not a redirecting endpoint.
        val redirect = Response(302, -1, byteArrayOf(), null, location = "https://cdn.example.invalid/cdn.mp4")
        exercise(listOf(redirect, interrupted, redirect, partial), original, redirect = true)
    } finally {
        base.deleteRecursively()
    }
    println("PASS real loopback: resumable bytes, If-Range, fallback, malformed ranges, changed ETag, 416, weak validators, redirect scope, persisted final reuse")
}
