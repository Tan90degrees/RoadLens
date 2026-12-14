package io.github.tan90degrees.roadlens

import kotlin.math.*

data class Lane(val lx:Float,val rx:Float,val topL:Float,val topR:Float,val axis:Float) {
    fun accepts(box:Box) = abs(box.x-axis) <= .22f
}

// Fit a pair of converging painted edges in normalized camera coordinates.
// Suppress the estimate unless there is independent support on both sides.
object LaneFit {
    const val W=160
    const val H=90
    fun find(rgb:IntArray):Lane? {
        val points=Array(2) { mutableListOf<Pair<Int,Int>>() }
        fun gray(i:Int):Int {
            val c=rgb[i]
            return ((c shr 16 and 255)+2*(c shr 8 and 255)+(c and 255))/4
        }
        for(y in 51..82) for(x in 5..154) {
            val i=y*W+x
            val v=gray(i)
            if(v<100 || v-gray(i-4)<32 || v-gray(i+4)<32) continue
            if(v<gray(i-1) || v<gray(i+1)) continue
            points[if(x<80) 0 else 1].add(x to y)
        }
        fun fit(side:Int):Pair<Float,Float>? {
            val pts=points[side]
            if(pts.size<13 || pts.size>260) return null
            var best=0
            var line:Pair<Float,Float>?=null
            for(k in 4..25) {
                val slope=k*.1f*(if(side==0) -1 else 1)
                val votes=IntArray(W)
                for((x,y) in pts) {
                    val at=(x-slope*(y-51)).roundToInt()
                    for(j in max(0,at-2)..min(W-1,at+2)) votes[j]++
                }
                val at=votes.indices.maxBy { votes[it] }
                if(votes[at]<=best) continue
                val rows=pts.filter { abs(it.first-at-slope*(it.second-51))<3 }.map { it.second }.distinct()
                if(rows.size>=14 && rows.last()-rows.first()>=19) {
                    best=votes[at]; line=at.toFloat() to slope
                }
            }
            return line
        }
        val (a,u)=fit(0) ?: return null
        val (b,v)=fit(1) ?: return null
        val l=a+31*u; val r=b+31*v
        if(b-a !in 6f..66f || l !in -8f..58f || r !in 102f..168f) return null
        val apex=(b-a)/(u-v)
        val center=(a+apex*u)/W
        if(apex !in -35f..-2f || center !in .28f.. .72f) return null
        return Lane(l/W,r/W,a/W,b/W,center)
    }
}

fun Box.overlap(o:Box):Float {
    val dx=min(x+w/2,o.x+o.w/2)-max(x-w/2,o.x-o.w/2)
    val dy=min(y+h/2,o.y+o.h/2)-max(y-h/2,o.y-o.h/2)
    val area=max(dx,0f)*max(dy,0f)
    return area/(w*h+o.w*o.h-area)
}

// Duplicate tiles may agree or contradict. Never discard disagreement by score.
fun mergeLights(input:List<Lamp>):List<Lamp> {
    val out=mutableListOf<Lamp>()
    for(lamp in input.sortedByDescending { it.score }) {
        val idx=out.indexOfFirst { it.box.overlap(lamp.box)>.45f }
        if(idx<0) out.add(lamp)
        else if(out[idx].hue!=lamp.hue || out[idx].way!=lamp.way)
            out[idx]=out[idx].copy(hue=Hue.OFF,way=Way.OTHER)
    }
    return out
}

object Decode {
    fun traffic(raw:FloatArray):List<Lamp> {
        val n=6300
        require(raw.size==12*n)
        val results=mutableListOf<Lamp>()
        for(i in 0 until n) {
            var best=0; var score=0f; var second=0f
            for(k in 0..7) {
                val value=raw[(4+k)*n+i]
                if(value>score) { second=score; score=value; best=k }
                else if(value>second) second=value
            }
            if(score<.38f) continue
            val box=Box(raw[i]/640,raw[i+n]/480,raw[i+2*n]/640,raw[i+3*n]/480)
            if(box.w<=0 || box.h<=0 || box.x !in 0f..1f || box.y !in 0f..1f) continue
            val way=when(best/2) { 0->Way.ROUND; 1->Way.LEFT; 2->Way.UP; else->Way.RIGHT }
            results.add(Lamp(box,if(best%2==0) Hue.RED else Hue.GREEN,if(score-second<.15f) Way.OTHER else way,score))
        }
        return mergeLights(results.sortedByDescending { it.score }.take(80))
    }

    fun bulbs(raw:FloatArray):List<Lamp> {
        val n=4096
        require(raw.size==48*n)
        val results=mutableListOf<Lamp>()
        for(a in 0..2) for(i in 0 until n) {
            val offset=a*16*n+i
            if(raw[offset+4*n]<.42f) continue
            fun value(k:Int)=raw[offset+k*n]
            val shape=(8..13).maxBy { value(it) }
            val color=(5..7).maxBy { value(it) }
            val score=value(4)*value(shape)
            if(score<.42f || value(color)<.65f) continue
            val hue=when(color) { 5->Hue.GREEN; 6->Hue.YELLOW; else->Hue.RED }
            val angle=atan2(value(15),value(14))
            val way=when {
                shape==8 -> Way.ROUND
                shape!=9 || hypot(value(15),value(14))<.3f -> Way.OTHER
                abs(angle)<.39f -> Way.UP
                abs(angle-1.5708f)<.39f -> Way.RIGHT
                abs(angle+1.5708f)<.39f -> Way.LEFT
                else -> Way.OTHER
            }
            val factor=when(a) { 0->7f; 1->14f; else->42f }/64f
            val box=Box((i%64+2*value(0)-.5f)/64,(i/64+2*value(1)-.5f)/64,
                factor*value(2)*value(2),factor*value(3)*value(3))
            if(box.w>0 && box.h>0) results.add(Lamp(box,hue,way,score))
        }
        return mergeLights(results.sortedByDescending { it.score }.take(64))
    }
}
