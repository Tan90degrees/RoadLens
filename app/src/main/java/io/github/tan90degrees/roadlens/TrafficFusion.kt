package io.github.tan90degrees.roadlens

import kotlin.math.abs

// Directions are visual estimates in the camera/road reference frame.
enum class EgoMotion(val label:String) {
    UNKNOWN("方向未确认"), STOPPED("画面近似静止"), FORWARD("疑似向前"),
    BACKWARD("疑似向后"), LEFT("疑似向左"), RIGHT("疑似向右")
}
enum class LeadMotion(val label:String) {
    UNKNOWN("未确认"), STOPPED("近似静止"), AWAY("疑似驶离"), APPROACH("疑似接近"),
    LEFT("画面向左"), RIGHT("画面向右")
}
data class TrafficState(val ego:EgoMotion,val lane:Boolean,val hue:Hue,val lead:LeadMotion?,
    val result:Result,val caution:Boolean=false)

internal fun Lane.centered():Boolean = lx in 0f.. .42f && rx in .58f..1f &&
    topL in 0f..1f && topR in 0f..1f && rx-lx>topR-topL && axis in .30f.. .70f

internal fun Lane.containsVehicle(box:Box):Boolean {
    val bottom=box.y+box.h/2
    if(bottom !in .63f.. .98f || box.w !in .10f.. .65f || box.h<=0f) return false
    val scale=(90f*bottom-51f)/31f
    val l=topL+(lx-topL)*scale
    val r=topR+(rx-topR)*scale
    val margin=(r-l)*.12f
    return box.x-box.w*.30f>l+margin && box.x+box.w*.30f<r-margin
}

// Only feed detections when the camera is approximately stationary.
internal class LeadTracking {
    private var last=-1L
    private var base:Box?=null
    private var stableSince=0L
    private var ready=false
    private var previous=LeadMotion.UNKNOWN
    private var count=0
    fun update(t:Long,car:Box?):LeadMotion {
        val b=base
        val gap=t-last
        last=t
        if(car==null || b==null || gap !in 1..500 || !b.matches(car)) {
            base=car; stableSince=t; ready=false; previous=LeadMotion.UNKNOWN; count=0
            return LeadMotion.UNKNOWN
        }
        val width=car.w/b.w
        val bottom=car.y+car.h/2-b.y-b.h/2
        val x=(car.x-b.x)/b.w
        val stable=abs(width-1f)<.07f && abs(bottom)<b.h*.10f && abs(x)<.15f
        if(!ready) {
            if(!stable) { base=car; stableSince=t }
            else if(t-stableSince>=1200) ready=true
        }
        if(!ready) return LeadMotion.UNKNOWN
        val now=when {
            width<.87f && bottom < -b.h*.09f && abs(x)<.24f -> LeadMotion.AWAY
            width>1.15f && bottom > b.h*.10f && abs(x)<.24f -> LeadMotion.APPROACH
            width in .89f..1.11f && abs(bottom)<b.h*.14f && x<-.23f -> LeadMotion.LEFT
            width in .89f..1.11f && abs(bottom)<b.h*.14f && x>.23f -> LeadMotion.RIGHT
            stable -> LeadMotion.STOPPED
            else -> LeadMotion.UNKNOWN
        }
        if(now!=previous) { previous=now; count=0 }
        return if(++count>=3) now else LeadMotion.UNKNOWN
    }
}

/** Pure, timestamp-driven policy shared by live camera and replay. */
internal class TrafficFusion(private val way:Way,private val watchLead:Boolean) {
    private var last=-1L
    private var stop=-1L
    private var motionAt=-1L
    private var moving=EgoMotion.UNKNOWN
    private var lampAt=-1L
    private var lamp:Lamp?=null
    private var redAnchor:Box?=null
    private var sent=false
    private var leadSeen=false
    private var laneRef:Lane?=null

    private fun clearSignal() { lamp=null; lampAt=-1; redAnchor=null }
    private fun clearStop() { stop=-1; leadSeen=false }

    fun step(t:Long,ego:EgoMotion,lanes:Lane?,lamps:List<Lamp>,lead:LeadMotion?):TrafficState {
        if(t-last !in 1..500) {
            clearSignal(); clearStop(); moving=EgoMotion.UNKNOWN; motionAt=-1; laneRef=null
            // Retain the per-stop sound latch through transient sensor gaps.
        }
        last=t
        if(ego!=moving) { moving=ego; motionAt=t }
        if(ego==EgoMotion.STOPPED) {
            if(stop<0) stop=t
        } else {
            // Unknown resets the observation timer but cannot clear evidence of a queued lead.
            stop=-1
            if(ego!=EgoMotion.UNKNOWN) {
                leadSeen=false
                if(t-motionAt>=1800) sent=false
            }
        }
        val lane=lanes?.takeIf { it.centered() }
        fun state(message:String,hue:Hue=Hue.OFF,cue:String?=null,caution:Boolean=false) =
            TrafficState(ego,lane!=null,hue,lead,Result(message,cue),caution)
        if(lane==null) {
            clearSignal(); stop=-1; laneRef=null
            return state("未确认本车道，暂不提醒")
        }
        val baseLane=laneRef
        if(baseLane!=null && (abs(baseLane.axis-lane.axis)>.045f ||
                abs(baseLane.lx-lane.lx)>.07f || abs(baseLane.rx-lane.rx)>.07f)) {
            clearSignal(); clearStop(); laneRef=lane
            return state("车道视角变化，重新确认")
        }
        if(baseLane==null) laneRef=lane
        if(ego==EgoMotion.UNKNOWN) { clearSignal(); return state("运动状态未确认，暂不提醒") }
        val chosen=lamps.filter { it.way==way }.singleOrNull()?.takeIf {
            abs(it.box.x-lane.axis)<=.14f && it.score>=.55f && it.hue!=Hue.OFF &&
                lamps.none { other -> other.way==Way.OTHER } &&
                (way!=Way.ROUND || lamps.size==1)
        }
        if(chosen==null) {
            clearSignal()
            return state("灯组归属或灯态未确认")
        }
        if(lamp?.box?.matches(chosen.box)!=true || redAnchor?.matches(chosen.box)==false) clearSignal()
        if(lamp?.hue!=chosen.hue) lampAt=t
        lamp=chosen
        if(chosen.hue==Hue.YELLOW || ego!=EgoMotion.STOPPED) redAnchor=null
        val duration=t-lampAt
        val stableHue=if(duration>=600) chosen.hue else Hue.OFF
        if(ego!=EgoMotion.STOPPED) {
            if(ego==EgoMotion.FORWARD && t-motionAt>=600 && duration>=900 &&
                (stableHue==Hue.RED || stableHue==Hue.YELLOW)) {
                return state("疑似前行，候选"+stableHue.label+"灯 · 请核对现场",stableHue,caution=true)
            }
            return state("移动中，仅观察",stableHue)
        }
        if(watchLead && lead==LeadMotion.STOPPED && chosen.hue!=Hue.GREEN) leadSeen=true
        if(t-stop<2000) return state("确认静止中",stableHue)
        if(chosen.hue==Hue.RED && duration>=1000) redAnchor=chosen.box
        if(chosen.hue==Hue.GREEN && duration>=600 && redAnchor!=null && !sent) {
            if(leadSeen && lead!=LeadMotion.AWAY) return state("疑似变绿，等待确认前车状态",stableHue)
            sent=true
            val cue=if(leadSeen) "疑似变绿，前车位置有变化，请核对现场"
                else "疑似变绿，请核对现场"
            return state(cue,stableHue,cue)
        }
        return state(when {
            chosen.hue==Hue.RED && redAnchor!=null -> "观察候选红灯"
            sent -> "本轮已提示"
            else -> "观察候选信号灯"
        },stableHue)
    }
}
