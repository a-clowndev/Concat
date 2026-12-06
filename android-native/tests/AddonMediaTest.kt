package app.concat.editor.media

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
    println("Media add-ons: 27 checks passed (HTTPS policy, file types, bounds, incomplete transfers, Pixabay source validation)")
}
