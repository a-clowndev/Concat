package app.concat.editor.ui.editor

fun main() {
    fun m(a: Double, b: Double) = MomentCandidate(a, b, "speech", 60)
    val result = momentSourceRanges(5.0, 30.0, 60.0, 30.0, listOf(m(15.0,25.0), m(1.0,10.0)))
    check(result == listOf(6.0 to 9.0, 20.0 to 10.0))
    check(runCatching { momentSourceRanges(0.0, 30.0, 30.0, 30.0, listOf(m(1.0, 31.0))) }.isFailure)
    check(runCatching { momentSourceRanges(0.0, 30.0, 30.0, 30.0, listOf(m(1.0, 11.0), m(10.0, 20.0))) }.isFailure)
    check(runCatching { momentSourceRanges(0.0, 30.0, 30.0, 30.0, listOf(m(0.001, 0.002))) }.isFailure)
    println("Auto Clip source ranges: 4 checks passed")
}
