package app.concat.editor.ui.editor

fun main() {
    val lines = listOf(SpeechLine(0.0, 15.0, "Kenapa penting?"), SpeechLine(15.0, 30.0, "Ini fakta yang penting."), SpeechLine(40.0, 55.0, "Bayangkan ini."), SpeechLine(55.0, 70.0, "Ini jawabannya."))
    val result = findMoments(lines, 80.0, 30.0, 2)
    check(result.map { it.start to it.end }.toSet() == setOf(0.0 to 30.0, 40.0 to 70.0))
    check(result.first().start == 0.0)
    check(result.first().score >= result.last().score)
    check(findMoments(lines, 80.0, 30.0, 1).size == 1)
    check(findMoments(emptyList(), 80.0).isEmpty())
    check(findMoments(listOf(SpeechLine(0.0, 3.0, "short")), 80.0, 30.0).isEmpty())
    check(runCatching { findMoments(listOf(SpeechLine(0.0, 81.0, "outside")), 80.0) }.isFailure)
    check(runCatching { findMoments(listOf(SpeechLine(10.0, 12.0, "late"), SpeechLine(1.0, 2.0, "early")), 80.0) }.isFailure)
    check(runCatching { findMoments(listOf(SpeechLine(Double.NaN, 12.0, "bad")), 80.0) }.isFailure)
    val longSpeech = listOf(
        SpeechLine(0.0, 30.0, "Why start here?"),
        SpeechLine(30.0, 60.0, "The first answer explains the question."),
        SpeechLine(60.0, 90.0, "The conclusion finishes the answer."),
        SpeechLine(90.0, 120.0, "Another topic begins here."),
    )
    val longMoment = findMoments(longSpeech, 120.0, 90.0, 1).single()
    check(longMoment.start == 0.0 && longMoment.end == 90.0)
    val withPointSegment = listOf(
        SpeechLine(0.0, 14.95, "Here is the introduction."),
        SpeechLine(14.95, 14.95, "Why?"),
        SpeechLine(14.95, 30.0, "Here is the answer."),
    )
    val surrounding = findMoments(withPointSegment, 30.0, 30.0, 1).single()
    check(surrounding.start == 0.0 && surrounding.end == 30.0 && "Why?" in surrounding.text)
    val timed = SpeechLine(1.0, 6.0, "one two three", listOf(
        TimedSpeechWord(1.0, 2.0, "one"), TimedSpeechWord(2.5, 3.0, "two", true),
        TimedSpeechWord(4.0, 6.0, "three")))
    val trimmed = captionWindow(listOf(timed), 2.0, 3.0).single()
    check(trimmed.text == "two" && trimmed.start == 0.5 && trimmed.end == 1.0)
    check(trimmed.words.single().keyword)
    check(captionWindow(listOf(SpeechLine(0.0, 2.0, "partial")), 1.0, 2.0).isEmpty())
    check(captionWindow(listOf(SpeechLine(2.0, 3.0, "whole")), 1.0, 3.0).single() == SpeechLine(1.0, 2.0, "whole"))
    check(captionWindow(listOf(SpeechLine(2.0, 2.0, "point")), 1.0, 3.0).isEmpty())
    val weighted = findMoments(longSpeech, 120.0, 45.0, 2, 30, 60, 1, listOf(25,20,15,15,10,10,5))
    check(weighted.isNotEmpty() && weighted.all { it.end - it.start in 30.0..60.0 })
    check(findMoments(longSpeech, 120.0, 45.0, 2, 30, 60, 99, listOf(25,20,15,15,10,10,5)).isEmpty())
    val words = List(7200) { index ->
        val start = index / 2.0
        SpeechLine(start, start + 0.4, listOf("pertama", "gunakan", "ukuran", "yang", "sesuai")[index % 5])
    }
    val ranked = findMoments(words, 3600.0, 90.0, 6)
    check(ranked.size == 6 && ranked.all { it.text.isNotEmpty() && it.end - it.start in 54.0..90.0 })
    check(ranked.sortedBy { it.start }.zipWithNext().all { (a, b) -> a.end <= b.start })
    val segmentCues = captionWindow(listOf(SpeechLine(0.0, 12.0, "first"), SpeechLine(12.0, 24.0, "second")),
        0.1, 23.8, allowSegmentClipping = true)
    check(segmentCues.map { it.text } == listOf("first", "second"))
    check(segmentCues.first().start == 0.0 && segmentCues.last().end <= 23.8 && segmentCues.all { it.words.isEmpty() })
    check(captionWindow(listOf(timed), 2.0, 3.0, allowSegmentClipping = true) == listOf(trimmed))
    println("Moment finder and caption window passed, including 60-minute word-level ranking and trimmed segment captions")
}
