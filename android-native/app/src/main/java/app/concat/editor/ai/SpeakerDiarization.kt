// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai

import app.concat.editor.ui.editor.SpeakerIdentity
import app.concat.editor.ui.editor.SpeakerSpan
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.*

/** Optional models, installed only with explicit speaker analysis. */
internal object LocalSpeakerDiarization {
    private const val RATE = 16000
    private const val WINDOW = 180.0
    private data class Model(val name: String, val url: String, val size: Long, val sha: String)
    private val segmentation = Model("pyannote-3-fp32.onnx",
        "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/9403a6902bb58e3d5ae8c7e77c3422de279db2e0/model.onnx",
        5992913, "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079")
    private val embedding = Model("eres2net-base.onnx",
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx",
        39593762, "f1ee61be04000b50392a63442e5dd9feaea7e81dddd494d3647cf1c3d88a1498")

    private suspend fun digest(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64*1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer,0,n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun install(dir: File, model: Model, progress: (String,Float)->Unit): File {
        dir.mkdirs()
        val file = File(dir,model.name)
        if (file.isFile && file.length() == model.size && digest(file) == model.sha) return file
        check(dir.usableSpace > model.size + 16*1024*1024) { "Not enough storage for speaker model." }
        val partial = File(dir,model.name+".part")
        try {
            val conn = URL(model.url).openConnection().apply { connectTimeout=15000; readTimeout=30000 }
            conn.getInputStream().use { input ->
                partial.outputStream().use { out ->
                    val buffer = ByteArray(64*1024)
                    var received = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        received += n
                        check(received <= model.size) { "Speaker model larger than expected." }
                        out.write(buffer,0,n)
                        progress("Downloading ${model.name}",received.toFloat()/model.size)
                    }
                }
            }
            check(partial.length() == model.size && digest(partial) == model.sha) { "Speaker model checksum mismatch." }
            Files.move(partial.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE)
            return file
        } finally { partial.delete() }
    }

    /** The caller provides exact, source-relative f32 little-endian mono PCM windows.
     * Process three-minute windows to avoid retaining an hour of Java PCM and native copies.
     * Reconcile IDs with real clean-speech embeddings, not the window-local cluster number. */
    suspend fun analyze(directory: File, temp: File, duration: Double, maxSpeakers: Int,
        decode: suspend (Double,Double,File)->Unit, progress: (String,Float)->Unit): List<SpeakerSpan> = withContext(Dispatchers.IO) {
        require(duration.isFinite() && duration > 0 && maxSpeakers in 1..32)
        val seg = install(directory,segmentation,progress)
        val emb = install(directory,embedding,progress)
        val embeddingConfig = SpeakerEmbeddingExtractorConfig(model=emb.absolutePath,numThreads=2,provider="cpu")
        val diarizer = OfflineSpeakerDiarization(config=OfflineSpeakerDiarizationConfig(
            segmentation=OfflineSpeakerSegmentationModelConfig(
                pyannote=OfflineSpeakerSegmentationPyannoteModelConfig(model=seg.absolutePath),numThreads=2,provider="cpu"),
            embedding=embeddingConfig,clustering=FastClusteringConfig(numClusters=-1,threshold=.5f)))
        try {
            val extractor = SpeakerEmbeddingExtractor(config=embeddingConfig)
            try {
                check(diarizer.sampleRate()==RATE) { "Unexpected speaker model sample rate." }
                val identity = SpeakerIdentity(maxSpeakers)
                val result = mutableListOf<SpeakerSpan>()
                val owner = currentCoroutineContext()
                val totalSamples = kotlin.math.round(duration*RATE).toLong()
                var offset = 0L
                while(offset < totalSamples) {
                    owner.ensureActive()
                    val count = minOf((WINDOW*RATE).toLong(),totalSamples-offset).toInt()
                    val start = offset.toDouble()/RATE
                    val length = count.toDouble()/RATE
                    progress("Decoding speaker audio",(offset.toDouble()/totalSamples).toFloat())
                    decode(start,length,temp)
                    check(temp.length()==count.toLong()*4) { "Incomplete audio for speaker analysis." }
                    val samples = FloatArray(count)
                    temp.inputStream().buffered().use { input ->
                        val bytes = ByteArray(64*1024)
                        var i=0
                        while(i<count) {
                            owner.ensureActive()
                            val n = minOf(bytes.size,(count-i)*4)
                            var read=0
                            while(read<n) {
                                val r=input.read(bytes,read,n-read)
                                check(r>0) { "Truncated speaker PCM." }; read+=r
                            }
                            ByteBuffer.wrap(bytes,0,n).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples,i,n/4)
                            i+=n/4
                        }
                    }
                    check(samples.all { it.isFinite() }) { "Invalid speaker PCM." }
                    val segments = diarizer.processWithCallback(samples,{ done,total,_ ->
                        progress("Detecting speakers",((offset+count*(done.toDouble()/total.coerceAtLeast(1)))/totalSamples).toFloat().coerceIn(0f,1f))
                        if(owner.isActive) 0 else 1
                    })
                    owner.ensureActive()
                    require(segments.all { it.start.isFinite() && it.end.isFinite() && it.start>=0 && it.end>it.start &&
                        it.end <= length+.03 && it.speaker>=0 }) { "Speaker model returned invalid timing." }
                    val used = mutableSetOf<Int>()
                    val groups = segments.groupBy { it.speaker }.values.sortedBy { parts -> parts.minOf { it.start } }
                    for (parts in groups) {
                        owner.ensureActive()
                        // Extract up to 8 s of the longest isolated speech. Overlapping
                        // voices are deliberately not used as speaker fingerprints.
                        val isolated = parts.filter { part -> segments.none { other ->
                            other.speaker != part.speaker && other.start < part.end && other.end > part.start } }
                            .sortedByDescending { it.end-it.start }
                        val fingerprints = mutableListOf<FloatArray>()
                        for (part in isolated.take(3)) {
                            val a = (part.start*RATE).toInt().coerceIn(0,count)
                            val b = minOf((part.end*RATE).toInt().coerceIn(a,count),a+8*RATE)
                            if(b-a<RATE) continue
                            val stream = extractor.createStream()
                            try {
                                stream.acceptWaveform(samples.copyOfRange(a,b),RATE)
                                stream.inputFinished()
                                if(extractor.isReady(stream)) fingerprints += extractor.compute(stream)
                            } finally { stream.release() }
                        }
                        val fingerprint = fingerprints.firstOrNull()?.let { first ->
                            if(fingerprints.any { it.size!=first.size }) null
                            else FloatArray(first.size){ i -> (fingerprints.sumOf { it[i].toDouble() }/fingerprints.size).toFloat() }
                        }
                        val id = identity.assign(fingerprint,used) ?: 0
                        if(id!=0) used += id
                        for (part in parts) {
                            val a=start+part.start
                            val b=minOf(start+length,start+part.end)
                            if(b>a) result+=SpeakerSpan(a,b,id)
                        }
                    }
                    offset+=count
                    progress("Detecting speakers",(offset.toDouble()/totalSamples).toFloat())
                }
                result.sortedBy { it.start }
            } finally { extractor.release() }
        } finally { diarizer.release(); temp.delete() }
    }
}
