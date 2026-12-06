// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai

/**
 * Sherpa-ONNX 2.0.3 JNI looks up invoke(IIJ)Ljava/lang/Integer; on the
 * concrete callback class. Kotlin 2.1's invokedynamic/desugared lambdas
 * implement only erased Function3.invoke(Object, Object, Object).
 * Keep this as a named function class, not a lambda passed directly to JNI.
 */
internal class SpeakerProgressCallback(
    private val offset: Long,
    private val count: Int,
    private val totalSamples: Long,
    private val isActive: () -> Boolean,
    private val progress: (String, Float) -> Unit,
) : (Int, Int, Long) -> Int {
    override fun invoke(done: Int, total: Int, arg: Long): Int {
        if (!isActive()) return 1
        val fraction = (done.toDouble() / total.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        progress("Detecting speakers", ((offset + count * fraction) / totalSamples).toFloat().coerceIn(0f, 1f))
        return if (isActive()) 0 else 1
    }

    // Fail as a normal job error before JNI, rather than letting a future
    // compiler/shrinker trigger the native library's pending-exception abort.
    fun requireNativeAbi() {
        val method = try {
            javaClass.getMethod("invoke", Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!)
        } catch (failure: NoSuchMethodException) {
            throw IllegalStateException("Incompatible speaker progress callback ABI.", failure)
        }
        check(method.returnType == java.lang.Integer::class.java) {
            "Incompatible speaker progress callback return type."
        }
    }
}
