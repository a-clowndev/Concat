package app.concat.editor.ui.editor

fun main() {
    val lines = listOf(SpeechLine(1.0, 11.0, "Tips", listOf(
        TimedSpeechWord(1.0, 1.5, "Tips"), TimedSpeechWord(2.0, 2.3, "salah"),
        TimedSpeechWord(6.0, 6.4, "uang"), TimedSpeechWord(10.0, 10.6, "success"))))
    val cues = clipCues(lines, 20.0)
    check(cues.map { it.at } == listOf(1.0, 6.0, 10.0))
    check(cues.map { it.keyword } == listOf("idea", "money", "success"))
    check(!isClipKeyword("salahkan"))
    check(isClipKeyword("PENTING!"))
    val slots = planBroll(listOf("one.mp4", "money.mp4", "three.mp4"), 20.0, cues, true, 0)
    check(slots.isNotEmpty())
    check(slots.all { it.at >= 0 && it.at + it.duration <= 20 })
    check(slots.zipWithNext().all { (a,b) -> a.at+a.duration <= b.at })
    check(slots.any { it.asset == "money.mp4" })
    check(planBroll(emptyList(), 20.0, cues, true, 0).isEmpty())
    check(planBroll(listOf("one"), 1.0, cues, true, 0).isEmpty())
    check(planBroll(listOf("one"), 20.0, cues, false, 0).size == 1)
    check(hookZoomAt(.5, 20.0, cues, false, true) > 1)
    check(hookZoomAt(18.0, 20.0, cues, false, true) == 1.0)
    check(hookZoomAt(20.0, 20.0, cues, true, false) == 1.08)
    val domain = listOf(SpeechLine(3.0, 5.0, "Pabrik kopi menggunakan espresso"), SpeechLine(8.0, 10.0, "Espresso sangat menarik"))
    check(suggestedStockQueries(domain).first() == "espresso")
    val relevant = planBroll(listOf("random.mp4", "coffee.mp4"), 16.0, emptyList(), true, 0, domain,
        mapOf("coffee.mp4" to "espresso kopi"))
    check(relevant.first().at == 3.0 && relevant.first().asset == "coffee.mp4")
    println("Clip decorations: 16 checks passed")
}
