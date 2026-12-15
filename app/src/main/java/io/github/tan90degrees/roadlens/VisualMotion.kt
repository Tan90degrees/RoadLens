package io.github.tan90degrees.roadlens

import kotlin.math.abs
import kotlin.math.sign

internal data class FlowPoint(val x:Int,val y:Int,val dx:Int,val dy:Int)

internal fun classifyFlow(points:List<FlowPoint>,cx:Float,cy:Float,quiet:Boolean?):EgoMotion {
    val left=points.filter { it.x<cx-12 }
    val right=points.filter { it.x>cx+12 }
    if(points.size<8 || left.size<3 || right.size<3) return EgoMotion.UNKNOWN
    fun agrees(p:(FlowPoint)->Boolean)=points.count(p)*4>=points.size*3 &&
        left.count(p)*3>=left.size*2 && right.count(p)*3>=right.size*2
    if(quiet==true && agrees { it.dx==0 && it.dy==0 }) return EgoMotion.STOPPED
    // Require agreement on both flanks relative to the road's vanishing point.
    fun radial(s:Int) = agrees { p ->
        val h=p.dx*s*sign(p.x-cx)
        val v=p.dy*s
        h>=1 && v>=0 && p.y>cy+3
    } && points.count { it.dy*s>0 }>=3
    if(radial(1)) return EgoMotion.FORWARD
    if(radial(-1)) return EgoMotion.BACKWARD
    if(agrees { it.dx>=2 && abs(it.dy)<=1 }) return EgoMotion.LEFT
    if(agrees { it.dx<=-2 && abs(it.dy)<=1 }) return EgoMotion.RIGHT
    return EgoMotion.UNKNOWN
}

/** Sparse block matching on the existing 160x90 luma image. No extra inference. */
internal class VisualMotion {
    private var time=-1L
    private var seen=-1L
    private var gray=IntArray(LaneFit.W*LaneFit.H)
    private var prior=gray.copyOf()
    private var candidate=EgoMotion.UNKNOWN
    private var since=0L
    private var accepted=EgoMotion.UNKNOWN

    fun observe(t:Long,rgb:IntArray,vp:VanishingPoint?,quiet:Boolean?):EgoMotion {
        val gap=t-seen
        seen=t
        if(gap in 1..500 && t-time in 1..159) {
            if(accepted==EgoMotion.STOPPED && quiet!=true || vp==null) {
                accepted=EgoMotion.UNKNOWN; candidate=EgoMotion.UNKNOWN
            }
            return accepted
        }
        for(i in rgb.indices) {
            val c=rgb[i]
            gray[i]=((c shr 16 and 255)+2*(c shr 8 and 255)+(c and 255))/4
        }
        val state=if(gap in 1..500 && t-time in 160..500 && vp!=null) match(vp,quiet)
            else EgoMotion.UNKNOWN
        val swap=prior; prior=gray; gray=swap
        time=t
        if(state!=candidate) { candidate=state; since=t }
        accepted=if(t-since>=450) state else EgoMotion.UNKNOWN
        return accepted
    }

    private fun match(vp:VanishingPoint,quiet:Boolean?):EgoMotion {
        val w=LaneFit.W
        val points=ArrayList<FlowPoint>(18)
        for(y in 53..79 step 13) for(x in 14..145 step 11) {
            // Suppress center tiles often dominated by the lead vehicle.
            if(abs(x-vp.center*w)<24 || abs(x-vp.center*w)>65) continue
            var variation=0
            for(j in -2..2) for(i in -2..1) {
                val k=(y+j)*w+x+i
                variation+=abs(prior[k+1]-prior[k])+abs(prior[k+w]-prior[k])
            }
            if(variation<400) continue
            var best=Int.MAX_VALUE; var next=Int.MAX_VALUE; var bx=0; var by=0
            for(dy in -4..4) for(dx in -8..8) {
                var sad=0
                for(j in -2..2) for(i in -2..2) {
                    val k=(y+j)*w+x+i
                    sad+=abs(prior[k]-gray[k+dy*w+dx])
                }
                if(sad<best) { next=best; best=sad; bx=dx; by=dy }
                else if(sad<next) next=sad
            }
            if(best>575 || next-best<maxOf(36,best/4) || abs(bx)==8 || abs(by)==4) continue
            points.add(FlowPoint(x,y,bx,by))
        }
        return classifyFlow(points,vp.center*w,vp.horizon*LaneFit.H,quiet)
    }
}
