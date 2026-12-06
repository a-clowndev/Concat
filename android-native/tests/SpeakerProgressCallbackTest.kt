package app.concat.editor.ai

fun main() {
    var active = true
    val updates = mutableListOf<Pair<String, Float>>()
    val callback = SpeakerProgressCallback(100, 200, 400, { active }) { stage, fraction ->
        updates += stage to fraction
    }

    // Exact GetMethodID contract from the pinned Sherpa JNI implementation;
    // getting only the Object/Object/Object bridge is not sufficient.
    val invoke = callback.javaClass.getMethod("invoke", Integer.TYPE, Integer.TYPE, java.lang.Long.TYPE)
    check(invoke.returnType == java.lang.Integer::class.java)
    callback.requireNativeAbi()
    check(invoke.invoke(callback, 1, 2, 0L) == 0)
    check(updates.single() == ("Detecting speakers" to .5f))
    println("PASS concrete JNI callback invoke(IIJ)Ljava/lang/Integer; and progress")

    // Function3's erased path must remain compatible too.
    val function: (Int, Int, Long) -> Int = callback
    check(function(0, 0, 0L) == 0)
    check(updates.last().second == .25f)
    check(function(3, 2, 0L) == 0)
    check(updates.last().second == .75f)
    check(function(-1, 2, 0L) == 0)
    check(updates.last().second == .25f)
    println("PASS Function3 bridge, bounded progress, and zero total")

    active = false
    val before = updates.size
    check(invoke.invoke(callback, 1, 2, 0L) == 1)
    check(updates.size == before)
    active = true
    val cancelling = SpeakerProgressCallback(0, 100, 100, { active }) { _, _ -> active = false }
    check(cancelling(1, 2, 0L) == 1)
    println("PASS cancellation before and during progress publication")
}
