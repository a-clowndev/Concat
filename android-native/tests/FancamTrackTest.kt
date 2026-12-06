package app.concat.editor.ai

import kotlin.math.abs

private fun box(x: Double, y: Double = 0.4, w: Double = 0.1, h: Double = 0.15) = FaceBox(x-w/2,y-h/2,w,h)
private fun near(a: Double,b: Double,tol: Double=1e-6) = check(abs(a-b)<tol) { "$a != $b" }

fun main() {
    check(primaryFaceIndex(emptyList()) == -1)
    check(primaryFaceIndex(listOf(box(0.2), box(0.5))) == 1)
    check(primaryFaceIndex(listOf(box(0.2,w=0.3,h=0.3), box(0.5))) == 0)
    println("PASS automatic primary subject: empty, central and size priority")
    val frames = (0..12).map { i -> FaceFrame(i/6.0,listOf(box(0.25+i*0.022,0.37+i*0.015),box(0.85))) }
    val selected=FancamConfig(1.0,frames[6].faces[0])
    val path=trackFancam(frames,selected)
    near(path.at(1.0).x,selected.face.cx)
    check(path.at(0.0).x<path.at(1.0).x && path.at(2.0).x>path.at(1.0).x)
    check(path.at(2.0).y>path.at(1.0).y && path.at(2.0).x<0.6)
    check(path.at(1.05).x in path.at(1.0).x..path.at(7/6.0).x)
    println("PASS bidirectional selected-subject tracking, smooth interpolation, x/y follow")
    val occluded=(0..12).map { i -> FaceFrame(i/6.0, if(i<4) listOf(box(0.3+i*0.01)) else listOf(box(0.8))) }
    val lost=trackFancam(occluded,FancamConfig(0.0,occluded[0].faces[0]))
    near(lost.at(2.0).x,lost.at(0.5).x)
    check(lost.at(2.0).x<0.4)
    println("PASS missing target holds framing, no distant subject switch")
    val ambiguous=listOf(FaceFrame(0.0,listOf(box(0.4))),FaceFrame(1/6.0,listOf(box(0.39),box(0.41))))
    near(trackFancam(ambiguous,FancamConfig(0.0,ambiguous[0].faces[0])).at(1/6.0).x,0.4)
    println("PASS ambiguous crossing holds position")
    check(runCatching { trackFancam(listOf(FaceFrame(0.0,listOf(box(0.8)))),FancamConfig(0.0,box(0.2))) }.isFailure)
    println("PASS vanished anchor rejected rather than silently switching")
    for ((w,h) in listOf(1920 to 1080,1080 to 1920,720 to 1280,640 to 1200)) {
        for (x in listOf(0.0,0.5,1.0)) for(y in listOf(0.0,0.5,1.0)) {
            val c=fancamCrop(FacePosition(x,y),w,h,1.5)
            near(c.width*w/(c.height*h),9.0/16.0)
            check(c.centerX-c.width/2>=-1e-9 && c.centerX+c.width/2<=1+1e-9)
            check(c.centerY-c.height/2>=-1e-9 && c.centerY+c.height/2<=1+1e-9)
        }
    }
    println("PASS crop math 9:16, landscape/portrait, x/y clamping without blank borders")

    val keys = planFancamTransformKeys(0.0, 2.0, 1920, 1080, 1080, 1920, 1.25, path::at)
    check(keys.size == 7)
    near(keys.first().at, 0.0)
    near(keys.last().at, 1.0)
    check(keys.all { it.scale in 1.0..8.0 && it.offsetX in -3.0..3.0 && it.offsetY in -3.0..3.0 })
    check(keys.first().offsetX > keys.last().offsetX)
    check(runCatching { planFancamTransformKeys(0.0, 601.0, 1920, 1080, 1080, 1920, 1.0, path::at) }.isFailure)
    println("PASS native transform key planning and invalid duration")
    val left = FaceBox(.1,.3,.2,.2)
    val right = FaceBox(.65,.25,.3,.3)
    val sceneFrames = (0..10).map { i -> FaceFrame(i.toDouble(), when {
        i < 3 -> listOf(left)
        i == 3 -> listOf(left, right) // transient prominence must not switch
        i == 4 -> emptyList()
        else -> listOf(right)
    }) }
    val dominant = trackDominantFaces(sceneFrames)
    check(dominant.at(4.0).x < .35)
    check(dominant.at(10.0).x > .60)
    check(runCatching { trackDominantFaces(listOf(FaceFrame(0.0, emptyList()))) }.isFailure)
    println("PASS persistent dominant face switching and brief occlusion")

    // Audio-modulated smaller speaker versus a large centered listener. A geometric
    // largest-face implementation would pick the listener and fail this acceptance check.
    val smallTalker = box(.22, .42, .12, .18)
    val largeListener = box(.70, .42, .31, .36)
    val rms = DoubleArray(121) { i ->
        if (i == 0) .04 else listOf(.027,.113,.060,.143,.045,.087,.031)[((i-1)/2)%7]
    }
    fun dualSpeakerFrames(switchAt: Int? = null, transient: IntRange? = null): List<SpeakerFrame> {
        var mouthL = .09; var mouthR = .09
        return rms.indices.map { i ->
            if (i > 0) {
                val speechRight = (switchAt != null && i >= switchAt) || (transient != null && i in transient)
                val direction = if (i%2 == 1) 1 else -1
                val quietMotion = listOf(.006,.017,.008,.013,.005)[((i-1)/2)%5]
                mouthL += direction * if (speechRight) quietMotion else rms[i] * .30
                mouthR += direction * if (speechRight) rms[i] * .30 else quietMotion
            }
            SpeakerFrame(i/6.0,listOf(SpeakerFace(largeListener,mouthR),SpeakerFace(smallTalker,mouthL)))
        }
    }
    val speaking = trackActiveSpeakers(dualSpeakerFrames(),rms)
    near(speaking.at(10.0).x,smallTalker.cx)
    near(speaking.at(18.0).x,smallTalker.cx)
    check(speaking.jumpTimes.isEmpty())
    println("PASS measured mouth/audio correlation selects smaller speaker rather than geometric dominant listener")

    val spokenSwitch = trackActiveSpeakers(dualSpeakerFrames(switchAt = 61),rms)
    near(spokenSwitch.at(2.0).x,smallTalker.cx)
    near(spokenSwitch.at(18.0).x,largeListener.cx)
    check(spokenSwitch.jumpTimes.size == 1) { "Unexpected switching times: ${spokenSwitch.jumpTimes}" }
    val switch = spokenSwitch.jumpTimes.single()
    check(switch in 9.0..13.0)
    near(spokenSwitch.at(switch-.001).x,smallTalker.cx)
    near(spokenSwitch.at(switch).x,largeListener.cx)
    val transient = trackActiveSpeakers(dualSpeakerFrames(transient = 61..62),rms)
    check(transient.jumpTimes.isEmpty()) { "Brief reaction hijacked speaker: ${transient.jumpTimes}" }
    println("PASS sustained speaker switch, hysteresis, and immediate camera jump without interpolating across room")
    val hinted = trackActiveSpeakers(dualSpeakerFrames(switchAt=61).mapIndexed { i, frame ->
        frame.copy(speakerHint=if(i<61) 1 else 2)
    }, rms)
    near(hinted.at(2.0).x,smallTalker.cx)
    near(hinted.at(18.0).x,largeListener.cx)
    check(hinted.jumpTimes.size==1)
    val hintWithoutMouth = trackActiveSpeakers(dualSpeakerFrames().map {
        it.copy(speakerHint=1,faces=it.faces.map { face -> face.copy(mouth=null) })
    }, rms)
    near(hintWithoutMouth.at(10.0).x,largeListener.cx)
    println("PASS speaker identities supplement strong mouth/audio evidence; labels alone do not identify a face")

    val oldShot = box(.22)
    val nextShot = box(.8)
    val shotFrames = (0..24).map { i ->
        SpeakerFrame(i/6.0,listOf(SpeakerFace(if (i<12) oldShot else nextShot)), cutBefore = i==12)
    }
    val progress = mutableListOf<Int>()
    val silent = trackActiveSpeakers(shotFrames, null) { progress += it }
    check(progress.last() == 100 && progress.zipWithNext().all { (a,b) -> a <= b })
    near(silent.at(1.999).x,.22)
    near(silent.at(2.0).x,.8)
    near(silent.at(3.0).x,.8)
    check(silent.jumpTimes == listOf(2.0))
    check(!isSceneCut(IntArray(144),IntArray(144) { if (it == 2) 255 else 0 }))
    check(isSceneCut(IntArray(144) { 20 }, IntArray(144) { 130 }))
    val cutKeys = planFancamTransformKeys(0.0,4.0,1920,1080,1080,1920,1.0,silent::at,silent.jumpTimes)
    val oldKey = cutKeys.single { abs(it.at*4.0-1.997)<1e-6 }
    val newKey = cutKeys.single { abs(it.at*4.0-2.0)<1e-6 }
    check(oldKey.offsetX > .1 && newKey.offsetX < -.1)
    check(cutKeys.zipWithNext().all { (a,b) -> (b.at-a.at)*4.0 > .001 })
    println("PASS luminance cut detection and native holding/jump keys on opposite sides of hard cut")

    val noSignalFrames = dualSpeakerFrames().map { it.copy(faces = it.faces.map { f -> f.copy(mouth = null) }) }
    val noSignal = trackActiveSpeakers(noSignalFrames,rms)
    near(noSignal.at(10.0).x,largeListener.cx)
    near(trackActiveSpeakers(dualSpeakerFrames(),DoubleArray(rms.size)).at(8.0).x,largeListener.cx)
    near(trackActiveSpeakers(dualSpeakerFrames(),null).at(8.0).x,largeListener.cx)
    val briefOcclusion = trackActiveSpeakers(dualSpeakerFrames().mapIndexed { i,frame ->
        if (i in 50..51) frame.copy(faces = frame.faces.filter { f -> f.box != smallTalker }) else frame
    }, rms)
    near(briefOcclusion.at(8.5).x,smallTalker.cx)
    near(briefOcclusion.at(12.0).x,smallTalker.cx)
    check(briefOcclusion.jumpTimes.isEmpty())
    val absent = trackActiveSpeakers(shotFrames.mapIndexed { i,frame ->
        if (i in 12..14) frame.copy(faces = emptyList()) else frame
    }, null)
    near(absent.at(2.0).x,.5)
    near(absent.at(2.5).x,.8)
    check(runCatching { trackActiveSpeakers(listOf(SpeakerFrame(0.0,emptyList())),null) }.isFailure)
    val cancellation = runCatching { trackActiveSpeakers(dualSpeakerFrames(),rms) {
        if (it >= 10) throw java.util.concurrent.CancellationException("Stopped")
    } }.exceptionOrNull()
    check(cancellation is java.util.concurrent.CancellationException)
    println("PASS missing/silent audio and landmarks use geometry fallback, cut without face centers, no-face and cancellation safe")
}
