package io.github.tan90degrees.roadlens

import kotlin.math.*

internal data class VanishingPoint(val center:Float,val horizon:Float)

/** Estimate a vanishing point, not camera intrinsics. Never fill in a missing lane. */
internal class RoadCalibration {
    private var last=-1L
    private val samples=ArrayDeque<VanishingPoint>()
    var stable:VanishingPoint?=null
        private set

    fun observe(time:Long, lane:Lane?):Lane? {
        val gap=time-last
        last=time
        val separation=lane?.let { it.rx-it.lx-it.topR+it.topL } ?: 0f
        if(gap !in 1L..500L || separation<.12f) reset()
        if(lane==null || separation<.12f) return null
        val current=VanishingPoint(lane.axis,(51f-31f*(lane.topR-lane.topL)/separation)/90f)
        if(current.center !in .28f.. .72f || current.horizon !in .18f.. .55f) {
            reset()
            return null
        }
        if(samples.any { abs(it.center-current.center)>.05f || abs(it.horizon-current.horizon)>.06f }) reset()
        samples.addLast(current)
        if(samples.size>12) samples.removeFirst()
        if(samples.size<5) return null
        val axis=samples.map { it.center }.sorted()[samples.size/2]
        stable=VanishingPoint(axis,samples.map { it.horizon }.sorted()[samples.size/2])
        return lane.copy(axis=axis)
    }
    private fun reset() { samples.clear(); stable=null }
}

/** The pinned v0.9.4 model has a fixed schema, unlike newer split vision/policy models. */
internal object ComboLayout {
    const val WIDTH=512
    const val HEIGHT=256
    const val PLANE=128*256
    const val FRAME=6*PLANE
    const val OUTPUT=6120
    const val FEATURES=5990
    const val HISTORY=99*128
    const val LANES=5*(33*15*2+1)
    const val PROBS=LANES+4*33*2*2
    const val EDGES=PROBS+8
    const val LEADS=EDGES+2*33*2*2
    const val PRESENCE=LEADS+2*51

    fun advance(history:ShortArray, output:ShortArray) {
        require(history.size==HISTORY && output.size==OUTPUT)
        history.copyInto(history,0,128)
        output.copyInto(history,HISTORY-128,FEATURES,FEATURES+128)
    }

    // Four interleaved luminance planes (00,10,01,11 in row/col order) followed by U,V.
    fun pack(pixels:IntArray, frames:ShortArray, half:ShortArray, first:Boolean) {
        require(pixels.size==WIDTH*HEIGHT && frames.size==2*FRAME && half.size==256)
        if(!first) frames.copyInto(frames,0,FRAME)
        var i=FRAME
        for(y in 0 until HEIGHT step 2) for(x in 0 until WIDTH step 2) {
            var rs=0; var gs=0; var bs=0
            for(k in 0..3) {
                val c=pixels[(y+k%2)*WIDTH+x+k/2]
                val r=c shr 16 and 255; val g=c shr 8 and 255; val b=c and 255
                rs+=r; gs+=g; bs+=b
                frames[i+k*PLANE]=half[16+((66*r+129*g+25*b+128) shr 8)]
            }
            frames[i+4*PLANE]=half[128+((-38*rs-74*gs+112*bs+512) shr 10)]
            frames[i+5*PLANE]=half[128+((112*rs-94*gs-18*bs+512) shr 10)]
            i++
        }
        if(first) frames.copyInto(frames,0,FRAME)
    }
}

internal data class RoadPoint(val x:Float,val y:Float)
internal data class RoadScene(val lines:List<List<RoadPoint>>,val left:Float,val right:Float,
                              val lead:Float,val leadX:Float?,val calibrated:Boolean)

internal fun decodeRoad(v:FloatArray,align:VanishingPoint?,aspect:Float,focal:Float):RoadScene {
    require(v.size==ComboLayout.OUTPUT && v.all { it.isFinite() })
    val a=align ?: VanishingPoint(.5f,.45f)
    fun prob(index:Int)=1f/(1f+exp(-v[index]))
    val left=prob(ComboLayout.PROBS+3)
    val right=prob(ComboLayout.PROBS+5)
    val lead=prob(ComboLayout.PRESENCE)
    val offset=ComboLayout.LEADS+if(v[ComboLayout.LEADS+48]>v[ComboLayout.LEADS+99]) 0 else 51
    val distance=v[offset].takeIf { lead>.7f && it in 1f..160f }
    // Single phone camera approximation. Only project plausible forward samples.
    fun curve(base:Int,show:Boolean):List<RoadPoint> {
        if(!show) return emptyList()
        return buildList {
            for(i in 5..21) {
                val depth=192f*i*i/1024f
                val x=a.center+focal*v[base+2*i]/depth
                val y=a.horizon+focal*aspect*(1.22f+v[base+2*i+1])/depth
                if(x !in 0f..1f || y !in 0f..1f) {
                    if(isNotEmpty()) break
                    continue
                }
                add(RoadPoint(x,y))
            }
        }
    }
    val lines=listOf(curve(ComboLayout.LANES+66,left>.6f),curve(ComboLayout.LANES+132,right>.6f),
        curve(ComboLayout.EDGES,v[ComboLayout.EDGES+132]<0f),
        curve(ComboLayout.EDGES+66,v[ComboLayout.EDGES+198]<0f))
    return RoadScene(lines,left,right,lead,distance,align!=null)
}
