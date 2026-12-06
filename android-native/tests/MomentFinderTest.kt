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
    println("Moment finder: 9 checks passed")
}
