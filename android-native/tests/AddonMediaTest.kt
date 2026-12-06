package app.concat.editor.media

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    check(DirectMediaDownload.validate("https://example.com/path.mp4?sig=123").host == "example.com")
    for (url in listOf("http://example.com/x.mp4", "file:///tmp/x.mp4", "https://key@example.com/x.mp4", "https://example.com/x.mp4#frag")) {
        check(runCatching { DirectMediaDownload.validate(url) }.isFailure)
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
    println("Media add-ons: 14 checks passed (HTTPS policy, file types, bounds, incomplete transfers, Pixabay source validation)")
}
