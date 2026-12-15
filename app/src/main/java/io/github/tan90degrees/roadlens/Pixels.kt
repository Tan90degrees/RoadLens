package io.github.tan90degrees.roadlens

import kotlin.math.*

fun color(pixel: Int): Hue {
    val r = pixel shr 16 and 255
    val g = pixel shr 8 and 255
    val b = pixel and 255
    return when {
        r > 125 && g > 100 && g > r*.55 && b < g*.6 && r > g*.85 -> Hue.YELLOW
        r > 115 && r > g*1.65 && r > b*1.45 -> Hue.RED
        g > 105 && g > r*1.55 && g > b*.96 -> Hue.GREEN
        else -> Hue.OFF
    }
}

class Patch(val w: Int, val h: Int, private val rgb: IntArray) {
    // Use the tight lit extent inside the housing, not the full detector box.
    // A clipped white core can erase the arrow. Do not guess its shape.
    fun clipped():Boolean = rgb.count {
        (it shr 16 and 255)>244 && (it shr 8 and 255)>244 && (it and 255)>244
    } > rgb.size*.22

    fun dominant():Hue {
        val counts=IntArray(4)
        for(p in rgb) counts[color(p).ordinal]++
        val best=(0..2).maxBy { counts[it] }
        if(counts[best]<5 || counts[best]*1.25<counts.take(3).sum()) return Hue.OFF
        return Hue.entries[best]
    }

    fun signal(): Pair<Hue,Way> {
        val counts = IntArray(4)
        val mask = IntArray(rgb.size) { color(rgb[it]).ordinal.also { k -> counts[k]++ } }
        val best = (0..2).maxBy { counts[it] }
        val unknown = Hue.OFF to Way.OTHER
        if (counts[best] < 18 || counts[best]*1.2 < counts.take(3).sum()) return unknown
        var l=w; var r=0; var t=h; var b=0
        for (i in mask.indices) if (mask[i]==best) {
            l=min(l,i%w); r=max(r,i%w); t=min(t,i/w); b=max(b,i/w)
        }
        val width=r-l+1; val height=b-t+1
        val fill=counts[best].toFloat()/(width*height)
        val hue=Hue.entries[best]
        if (min(width,height)<6 || width.toFloat()/height !in .65f..1.55f) return unknown
        if (fill in .65f.. .91f && width.toFloat()/height in .8f..1.25f) return hue to Way.ROUND
        if (fill !in .18f.. .64f || min(width,height)<9) return unknown
        val scores=listOf(Way.LEFT,Way.RIGHT,Way.UP).map { dir ->
            var hits=0; var union=0
            for (y in t..b) for (x in l..r) {
                val u=(x-l+.5)/width; val v=(y-t+.5)/height
                val a=when(dir) { Way.LEFT->u; Way.RIGHT->1-u; else->v }
                val d=abs((if(dir==Way.UP) u else v)-.5)
                val expected=(a<=.56 && d<=a+.07 && d>=a-.24) || d<.125
                val lit=mask[y*w+x]==best
                if (lit && expected) hits++
                if (lit || expected) union++
            }
            dir to hits.toFloat()/union
        }.sortedByDescending { it.second }
        return if (scores[0].second>.58f && scores[0].second-scores[1].second>.07f)
            hue to scores[0].first else unknown
    }

    // Search for separated seven-segment digits in a narrow strip next to a lamp.
    fun countdown(hue: Hue): Int? {
        if (hue==Hue.OFF) return null
        val lit=BooleanArray(rgb.size) { color(rgb[it])==hue }
        val digits=mutableListOf<Int>()
        var x=0
        fun active(i:Int) = i<w && (0 until h).any { lit[it*w+i] }
        while (x<w) {
            if (!active(x)) { x++; continue }
            val start=x
            while (active(x)) x++
            val dx=x-start
            var top=h; var bottom=0
            for (y in 0 until h) for (i in start until x) if(lit[y*w+i]) {
                top=min(top,y); bottom=max(bottom,y)
            }
            val dy=bottom-top+1
            if (dy<12 || dx<2 || dx>dy*.84) continue
            if (dx<dy*.28) { digits.add(1); continue }
            fun on(u:Double,v:Double):Boolean {
                val cx=start+((dx-1)*u).roundToInt(); val cy=top+((dy-1)*v).roundToInt()
                return (max(top,cy-1)..min(bottom,cy+1)).any { j ->
                    (max(start,cx-1)..min(x-1,cx+1)).any { i -> lit[j*w+i] }
                }
            }
            val bits=listOf(on(.5,.06),on(.9,.25),on(.9,.75),on(.5,.94),
                on(.1,.75),on(.1,.25),on(.5,.5)).fold(0) { n,z -> n*2+if(z)1 else 0 }
            val digit=listOf(126,48,109,121,51,91,95,112,127,123).indexOf(bits)
            if (digit<0) return null
            digits.add(digit)
        }
        return if (digits.size in 1..2) digits.joinToString("").toInt() else null
    }
}

class Motion {
    private var prior: IntArray? = null
    private var reference: IntArray? = null
    private var time = 0L
    fun estimate(t:Long, sample:IntArray):Boolean? {
        val p=prior; prior=sample
        if (p==null || t-time !in 1..500 || sample.max()-sample.min()<40 ||
            sample.indices.drop(1).count { abs(sample[it]-sample[it-1])>12 } < sample.size/10) {
            time=t; reference=null; return null
        }
        time=t
        val ref=reference ?: p.also { reference=it }
        val n=sample.indices.count { abs(sample[it]-p[it])>22 || abs(sample[it]-ref[it])>28 }
        if (n > sample.size*.15) { reference=sample; return false }
        return true
    }
}
