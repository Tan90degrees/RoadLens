package io.github.tan90degrees.roadlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.*

data class Reading(val lamps:List<Lamp>, val result:Result, val ms:Long, val still:Boolean?,
    val lane:Lane?,val engine:String,val trafficState:TrafficState?=null)

internal class Vision(private val context: Context, private val way: Way, private val follow: Boolean,
    specialist:Specialist<Bitmap>?=null, reviewer:SceneReviewer<Bitmap>?=null) : AutoCloseable {
    private val prefs=context.getSharedPreferences("lens",Context.MODE_PRIVATE)
    private val useDriver=prefs.getBoolean("npu",false)
    private val zoom=prefs.getBoolean("zoom",true)
    private val gpu=prefs.getBoolean("gpu",false)
    private val weights=if(prefs.getBoolean("custom",false)) {
        runCatching { TrafficRules.model(context.filesDir).readBytes() }.getOrNull()
            ?.takeIf { it.size.toLong()==TrafficRules.SIZE }
    } else null
    private val custom=weights!=null
    private val traffic=if(custom) Network(context,Model.TRAFFIC,gpu,useDriver,weights) else null
    private val bulbs=Network(context,Model.LAMP,gpu,useDriver)
    private val stage=SecondStage(specialist ?: Specialist(::recognize), reviewer)
    private var plan=SearchPlan()
    private var tracker=RegionTracker()
    private var nextLead=-1L
    private var lastLead=LeadMotion.UNKNOWN
    private var templateUsed=false
    private val small=Bitmap.createBitmap(LaneFit.W,LaneFit.H,Bitmap.Config.ARGB_8888)
    private val canvas=android.graphics.Canvas(small)
    private val scalePaint=android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
    private val rgb=IntArray(LaneFit.W*LaneFit.H)
    private val road=if(!custom || follow) Network(context,Model.ROAD,gpu,useDriver) else null
    private var fusion=TrafficFusion(way,follow)
    private var lead=LeadTracking()
    private var egoMotion=VisualMotion()
    private var motion=Motion()
    private var calibration=RoadCalibration()

    // Camera/lens/zoom changes invalidate position and temporal state, while compiled
    // networks can remain on the same analysis thread.
    fun resetGeometry() {
        plan=SearchPlan()
        tracker=RegionTracker()
        fusion=TrafficFusion(way,follow)
        lead=LeadTracking()
        egoMotion=VisualMotion()
        lastLead=LeadMotion.UNKNOWN
        motion=Motion()
        calibration=RoadCalibration()
        stage.reset()
        nextLead=-1L
    }

    private val vehicleLabels=setOf("car","bus","truck")

    private fun Bitmap.patch(r: Rect): Patch {
        val data=IntArray(r.width()*r.height())
        getPixels(data,0,r.width(),r.left,r.top,r.width(),r.height())
        return Patch(r.width(),r.height(),data)
    }
    private fun Box.rect(w:Int,h:Int):Rect? {
        val r=Rect(((x-this.w/2)*w).toInt(),((y-this.h/2)*h).toInt(),
            ceil((x+this.w/2)*w).toInt(),ceil((y+this.h/2)*h).toInt())
        return r.takeIf { it.intersect(0,0,w,h) && it.width()>=4 && it.height()>=4 }
    }
    private fun validate(frame:Bitmap,lamp:Lamp):Lamp {
        val r=lamp.box.rect(frame.width,frame.height) ?: return lamp.copy(way=Way.OTHER)
        val pixels=frame.patch(r)
        val hue=pixels.dominant()
        if(pixels.clipped() || hue==Hue.OFF || hue!=lamp.hue)
            return lamp.copy(way=Way.OTHER,hue=hue)
        val strip=Rect(r.right,r.top,min(frame.width,r.right+2*r.height()),r.bottom)
        return lamp.copy(seconds=if(strip.isEmpty) null else frame.patch(strip).countdown(hue))
    }

    private fun recognize(frame:Bitmap,target:Target):List<Lamp> {
        val housing=target.detection
        val r=housing.box.rect(frame.width,frame.height) ?: return emptyList()
        val win=bulbs.window(frame,target.crop)
        val results=Decode.bulbs(bulbs.read(frame,win).single()).mapNotNull { bulb ->
            val b=win.unproject(bulb.box) ?: return@mapNotNull null
            if(!housing.box.containsCenter(b)) return@mapNotNull null
            val light=validate(frame,bulb.copy(box=b))
            light.copy(box=housing.box,score=min(housing.score,light.score))
        }
        if(results.isNotEmpty()) return results
        templateUsed=true
        val pixels=frame.patch(r)
        if(pixels.clipped()) return emptyList()
        val (hue,dir)=pixels.signal()
        // A template-only guess is diagnostic. A fresh TrafficRules label can corroborate it.
        val supported=custom && target.fresh && hue==housing.hue && dir==housing.way
        return listOf(housing.copy(hue=hue,way=dir,score=if(supported) housing.score else 0f))
    }

    private fun detect(frame:Bitmap,area:Box=fullImage):List<Pair<Box,Pair<String,Float>>> {
        val detector=requireNotNull(road)
        val win=detector.window(frame,area)
        return Heads.road(detector.read(frame,win)).mapNotNull { (b,cat) ->
            win.unproject(b)?.let { it to cat }
        }
    }

    private fun scan(frame:Bitmap,area:Box):List<Lamp> {
        val detector=traffic
        if(detector!=null) {
            val win=detector.window(frame,area)
            return Decode.traffic(detector.read(frame,win).single()).mapNotNull { lamp ->
                win.unproject(lamp.box)?.let { lamp.copy(box=it) }
            }
        }
        return detect(frame,area).mapNotNull { (b,cat) ->
            if(cat.first=="traffic light") Lamp(b,Hue.OFF,Way.OTHER,cat.second) else null
        }
    }

    fun read(frame: Bitmap, t: Long): Reading {
        val start=System.nanoTime()
        val w=frame.width; val h=frame.height
        canvas.drawBitmap(frame,null,Rect(0,0,LaneFit.W,LaneFit.H),scalePaint)
        small.getPixels(rgb,0,LaneFit.W,0,0,LaneFit.W,LaneFit.H)
        val lane=calibration.observe(t,LaneFit.find(rgb))
        val still=motion.estimate(t,IntArray(320) { i ->
            val x=if(i%16<8) i%16+1 else i%16+24
            val c=rgb[(50+i/16*2)*90/100*160+x*4]
            ((c shr 16 and 255)+2*(c shr 8 and 255)+(c and 255))/4
        })
        val ego=egoMotion.observe(t,rgb,calibration.stable,still)
        val prior=plan.reuse(t,still)?.let { tracks ->
            tracks.mapNotNull { lamp -> tracker.update(lamp.box,rgb)?.let { lamp.copy(box=it) } }
                .takeIf { it.size==tracks.size }
        }
        var scans=0
        val boxes=prior ?: run {
            val candidates=scan(frame,Box(.5f,.365f,1f,.73f)).toMutableList()
            scans++
            if(zoom && still==true && candidates.none { it.score>=.6f && it.box.h>.07f }) {
                plan.zoom(t)?.let { candidates+=scan(frame,it); scans++ }
            }
            mergeLights(candidates).also { plan.scanned(t,it); tracker.remember(rgb) }
        }
        // Do not silently drop a competing signal if the scene exceeds the compute budget.
        val crowded=boxes.size>3
        if(still!=true || boxes.isEmpty() || crowded) stage.reset()
        templateUsed=false
        val lamps=if(crowded) listOf(Lamp(boxes.first().box,Hue.OFF,Way.OTHER,0f))
            else boxes.flatMap { housing ->
                val target=Target(t,housing,housing.box.context(w,h),prior==null)
                stage.read(frame,target).ifEmpty { listOf(Lamp(housing.box,Hue.OFF,Way.OTHER,0f)) }
            }
        if(templateUsed || lamps.any { it.way==Way.OTHER || it.score<.45f }) plan.invalidate()
        if(follow) {
            if(ego!=EgoMotion.STOPPED || lane?.centered()!=true || crowded) {
                nextLead=-1L
                lastLead=lead.update(t,null)
            } else if(t>=nextLead || nextLead-t>300) {
                nextLead=t+220
                val car=detect(frame).filter { (b,c) ->
                    c.first in vehicleLabels && c.second>=.55f && lane.containsVehicle(b)
                }.singleOrNull()?.first
                lastLead=lead.update(t,car)
            }
        }
        val state=fusion.step(t,ego,lane,lamps,lastLead.takeIf { follow })
        return Reading(lamps,state.result,(System.nanoTime()-start)/1000000,still,lane,
            "方案 A · "+(if(prior!=null) "复用位置" else "定位 $scans 次")+
                " · 复核 "+(if(crowded) 0 else boxes.size)+" 组\n"+
                listOfNotNull(road?.report,traffic?.report,bulbs.report).joinToString("\n"),state)
    }
    override fun close() {
        road?.close()
        traffic?.close()
        stage.close()
        bulbs.close()
        small.recycle()
    }
}
