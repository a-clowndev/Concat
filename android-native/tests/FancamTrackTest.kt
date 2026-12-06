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
}
