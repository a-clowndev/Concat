package app.concat.editor.ui.editor

import java.nio.file.Files
import java.util.Properties

fun main() {
    var passed=0
    fun pass(label:String){ passed++;println("PASS $label") }
    val ids=SpeakerIdentity(3)
    val a=floatArrayOf(1f,0f,0f);val b=floatArrayOf(0f,1f,0f)
    check(ids.assign(a,emptySet())==1)
    check(ids.assign(b,setOf(1))==2)
    check(ids.assign(floatArrayOf(.98f,.06f,0f),emptySet())==1)
    check(ids.assign(floatArrayOf(.03f,.99f,0f),setOf(1))==2)
    check(ids.assign(a,setOf(1))==null)
    check(ids.assign(floatArrayOf(.7f,.7f,0f),emptySet())==null)
    check(ids.assign(floatArrayOf(Float.NaN,0f,0f),emptySet())==null)
    check(ids.assign(floatArrayOf(0f,0f,1f),emptySet())==3)
    check(ids.assign(floatArrayOf(-1f,0f,0f),emptySet())==null)
    pass("window-local speaker reordering, ambiguous similarity, missing embedding, cap and duplicate rejection")
    val spans=listOf(SpeakerSpan(0.0,3.0,1),SpeakerSpan(3.0,5.0,2),
        SpeakerSpan(5.0,6.0,1),SpeakerSpan(5.0,6.0,2))
    check(speakerFor(1.0,2.0,spans)==1)
    check(speakerFor(3.5,4.5,spans)==2)
    check(speakerFor(5.0,6.0,spans)==null)
    check(speakerFor(0.0,2.0,listOf(SpeakerSpan(0.0,2.0,1),SpeakerSpan(0.0,2.0,0)))==null)
    check(speakerFor(7.0,8.0,spans)==null)
    check(speakerFor(0.0,3.0,listOf(SpeakerSpan(0.0,1.0,1),SpeakerSpan(0.0,1.0,1)))==null)
    val original=SpeechLine(1.0,6.0,"hello world answer both",listOf(
        TimedSpeechWord(1.0,2.0,"hello"),TimedSpeechWord(2.0,3.0,"world"),
        TimedSpeechWord(3.1,4.9,"answer"),TimedSpeechWord(5.1,5.9,"both")))
    val attributed=attributeSpeakers(listOf(original),spans)
    check(attributed.map { it.speaker }==listOf(1,2,null))
    check(attributed.flatMap { it.words }==original.words)
    check(attributed.joinToString(" "){it.text}==original.text)
    check(captionWindow(attributed,3.0,3.0).first().speaker==2)
    check(captionWindow(attributed,3.0,3.0).first().withSpeakerLabel()=="Speaker 2: answer")
    val untimed=SpeechLine(2.0,4.0,"mixed")
    check(attributeSpeakers(listOf(untimed),spans).single()==untimed)
    val mismatch=original.copy(text="hello world omitted answer both")
    check(attributeSpeakers(listOf(mismatch),spans).single().text==mismatch.text)
    pass("overlap/silence stay unknown; timed words preserved through attribution, trim and caption label")
    val dialogue=listOf(SpeechLine(0.0,10.0,"Kenapa ini?",speaker=1),SpeechLine(10.0,20.0,"Ini jawaban",speaker=2),
        SpeechLine(20.0,30.0,"Mengapa begitu?",speaker=1))
    val ranking=findMoments(dialogue,30.0,30.0,1,preset=ContentPreset.PODCAST).single()
    check(ranking.start==0.0 && ranking.end==30.0 && "2 speakers" in ranking.reason)
    check(recommendContentPreset(dialogue)==ContentPreset.PODCAST)
    check(recommendContentPreset(listOf(SpeechLine(0.0,10.0,"klik install langkah selanjutnya")))==ContentPreset.TUTORIAL)
    check(recommendContentPreset(listOf(SpeechLine(0.0,10.0,"ordinary speech")))==ContentPreset.AUTO)
    pass("content-specific ranking uses actual speaker and transcript evidence, generic when uncertain")
    val opts=BatchOptions(false,false,"concat.highlight","bottom",false,"",false,
        contentPreset=ContentPreset.PODCAST,localSpeakers=true,maxSpeakers=4,speakerCaptions=true)
    val props=Properties();opts.write(props,"test");check(readBatchOptions(props,"test")==opts)
    check(opts.fingerprint()!=opts.copy(speakerCaptions=false).fingerprint())
    check(opts.applyTemplate(opts.copy(localSpeakers=false,contentPreset=ContentPreset.CUSTOM)).localSpeakers)
    check(opts.applyTemplate(opts.copy(localSpeakers=false,contentPreset=ContentPreset.CUSTOM)).contentPreset==ContentPreset.PODCAST)
    val dir=Files.createTempDirectory("speaker-review-test").toFile()
    try {
        val store=AutoClipReviewStore(dir.resolve("review.properties"))
        val source=AutoClipSource("timeline","clip","media","track",0.0,30.0,"source.mp4",30.0)
        val before=AutoClipState(source=source,lines=dialogue,jobOptions=opts,speakersAnalyzed=true,
            speechMetrics=SpeechRunMetrics("large-v3-turbo-q5_0",15000,524288,2))
        store.save(before)
        val loaded=store.load()
        check(loaded==before)
        check(loaded.speechMetrics!!.rtf(30.0)==.5)
    } finally { dir.deleteRecursively() }
    pass("speaker analysis, optional settings, labels, and measured ASR metrics persist across restart")
    println("$passed/4 speaker pipeline tests passed")
}
