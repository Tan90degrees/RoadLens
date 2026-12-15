package io.github.tan90degrees.roadlens

import kotlin.math.*

/** Coordinate transforms are in normalized, upright image space, including letterbox padding. */
internal data class Window(val src:Box, val content:Box) {
    fun unproject(b:Box):Box? {
        val x=(b.x-content.x)/content.w
        val y=(b.y-content.y)/content.h
        if(abs(x)>.5f || abs(y)>.5f || b.w<=0 || b.h<=0) return null
        val w=b.w/content.w
        val h=b.h/content.h
        if(w>1.1f || h>1.1f) return null
        return Box(src.x+x*src.w,src.y+y*src.h,w*src.w,h*src.h)
    }
    companion object {
        fun fit(src:Box, width:Int, height:Int, tw:Int, th:Int):Window {
            val ratio=src.w*width*th/(src.h*height*tw)
            return Window(src,Box(.5f,.5f,min(ratio,1f),min(1/ratio,1f)))
        }
    }
}

internal val fullImage=Box(.5f,.5f,1f,1f)
internal fun Box.padded(factor:Float):Box {
    val left=max(0f,x-w*factor/2)
    val right=min(1f,x+w*factor/2)
    val top=max(0f,y-h*factor/2)
    val bottom=min(1f,y+h*factor/2)
    return Box((left+right)/2,(top+bottom)/2,right-left,bottom-top)
}

// Only geometry may be reused. A previous colour must never become evidence for a new frame.
internal class SearchPlan {
    private var lastScan=-1L
    private var previous=-1L
    private var nextRight=false
    private var lastZoom=-1000L
    private var tracks=emptyList<Lamp>()
    fun reuse(t:Long,still:Boolean?):List<Lamp>? {
        if(still!=true || t-previous !in 1..500 || t-lastScan !in 1..260) tracks=emptyList()
        previous=t
        return tracks.takeIf { it.isNotEmpty() }
    }
    fun zoom(t:Long):Box? {
        if(t>=lastZoom && t-lastZoom<240) return null
        lastZoom=t
        val x=if(nextRight) .70f else .30f
        nextRight=!nextRight
        return Box(x,.35f,.60f,.50f)
    }
    fun scanned(t:Long, boxes:List<Lamp>) {
        lastScan=t
        tracks=if(boxes.size in 1..3) boxes.map { Lamp(it.box,Hue.OFF,Way.OTHER,it.score) } else emptyList()
    }
    fun invalidate() { tracks=emptyList() }
}

/** Second-stage plugin contract. Positions refer to the original image, time to the source frame. */
internal data class Target(val time:Long,val detection:Lamp,val crop:Box,val fresh:Boolean)
internal fun interface Specialist<F> { fun read(frame:F,target:Target):List<Lamp> }

// Future scene reviewers own their input snapshots. Replies cannot originate a notification.
internal data class Review(val time:Long,val box:Box,val way:Way,val hue:Hue)
internal interface SceneReviewer<F>:AutoCloseable {
    fun offer(frame:F, target:Target, primary:List<Lamp>)
    fun latest():Review?
}

internal fun confirmed(result:Lamp, target:Target, review:Review?):Lamp {
    val d=target.detection
    val conflict=target.fresh && d.hue!=Hue.OFF &&
        (d.hue!=result.hue || d.way==Way.OTHER || d.way!=result.way)
    val veto=review!=null && review.time==target.time && review.box.matches(d.box) &&
        (review.hue!=result.hue || review.way!=result.way)
    return if(conflict || veto) result.copy(way=Way.OTHER,score=0f) else result
}

internal class SecondStage<F>(private val expert:Specialist<F>,
                             private val reviewer:SceneReviewer<F>?=null):AutoCloseable {
    // Only a requested, recent review of the same continuously observed ROI can veto.
    private val pending=mutableListOf<Target>()
    private var last=-1L
    fun reset() { pending.clear() }
    fun read(frame:F,target:Target):List<Lamp> {
        val results=expert.read(frame,target)
        val review=reviewer?.let { provider ->
            if(target.time<last || target.time-last>500) reset()
            last=target.time
            pending.removeAll { target.time-it.time !in 0L..450L }
            val box=target.detection.box
            if((results.isEmpty() || results.any { it.way==Way.OTHER || it.score<.65f }) &&
                pending.size<3 && pending.none { it.detection.box.matches(box) }) {
                pending.add(target)
                provider.offer(frame,target,results)
            }
            provider.latest()?.let { reply ->
                val request=pending.singleOrNull {
                    it.time==reply.time && it.detection.box.matches(reply.box) && it.detection.box.matches(box)
                }
                if(request==null) null else {
                    pending.remove(request)
                    reply.copy(time=target.time)
                }
            }
        }
        return results.map { confirmed(it,target,review) }
    }
    override fun close() { reviewer?.close() }
}

internal fun Box.context(width:Int,height:Int):Box {
    val side=max(w*width,h*height)*3f
    return Box(x,y,side/width,side/height).padded(1f)
}
internal fun Box.containsCenter(b:Box)=abs(b.x-x)<=.55f*w && abs(b.y-y)<=.55f*h

// Ignore results from disabled backends. NNAPI is a fallback with unknown placement.
internal fun ranked(order:List<Backend>, times:Map<Backend,Long>):List<Backend> {
    val measured=order.filter { (times[it] ?: 0)>0L }.sortedBy { times.getValue(it) }
    return if(Backend.CPU in measured) measured+order.filterNot { it in measured } else order
}

// Sparse block matching in the downsampled road frame. Limit drift to a small fraction
// of the original box and reset on texture changes instead of integrating shifts over time.
internal class RegionTracker {
    private val reference=IntArray(LaneFit.W*LaneFit.H)
    fun remember(rgb:IntArray) { rgb.copyInto(reference) }
    fun update(box:Box,rgb:IntArray):Box? {
        val w=LaneFit.W
        val h=LaneFit.H
        val cx=(box.x*w).toInt()
        val cy=(box.y*h).toInt()
        val hw=(box.w*w*.7f).roundToInt().coerceIn(4,12)
        val hh=(box.h*h*.7f).roundToInt().coerceIn(4,10)
        val l=max(2,cx-hw)
        val r=min(w-3,cx+hw)
        val top=max(2,cy-hh)
        val bottom=min(h-3,cy+hh)
        if(r-l<4 || bottom-top<4) return null
        fun cost(dx:Int,dy:Int):Int {
            var total=0
            for(y in top..bottom) for(x in l..r) {
                val i=y*w+x
                total+=abs((reference[i] shr 8 and 255)-(rgb[i+dy*w+dx] shr 8 and 255))
            }
            return total
        }
        val origin=cost(0,0)
        var best=origin
        var x=0; var y=0
        for(dy in -2..2) for(dx in -2..2) {
            val score=cost(dx,dy)
            if(score<best) { x=dx; y=dy; best=score }
        }
        if(best>(r-l+1)*(bottom-top+1)*22) return null
        if(best>=origin*.75f) return box
        val next=box.copy(x=box.x+x.toFloat()/w,y=box.y+y.toFloat()/h)
        return next.takeIf { it.matches(box) }
    }
}

// Count completed analyses, not PreviewView refreshes. Include image conversion and rotation.
internal class AnalysisMeter {
    private val times=ArrayDeque<Pair<Long,Long>>()
    private var lastUpdate=-1L
    private var summary="统计识别耗时中"
    fun record(start:Long,end:Long):String {
        times.addLast(end to (end-start))
        if(times.size>40) times.removeFirst()
        if(times.size>=5 && end-lastUpdate>=600) {
            lastUpdate=end
            val span=(end-times.first().first).coerceAtLeast(1)
            val hz=(times.size-1)*1000f/span
            val p95=times.map { it.second }.sorted()[ceil(.95*times.size).toInt()-1]
            summary=java.lang.String.format(java.util.Locale.ROOT,"识别 %.1f FPS · 处理 P95 %d ms",hz,p95)
        }
        return summary
    }
}
