package io.github.tan90degrees.roadlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlin.math.*

data class Reading(val lamps:List<Lamp>, val result:Result, val ms:Long, val still:Boolean?,
    val lane:Lane?,val engine:String)

class Vision(private val context: Context, way: Way, private val follow: Boolean) : AutoCloseable {
    private val prefs=context.getSharedPreferences("lens",Context.MODE_PRIVATE)
    private val useDriver=prefs.getBoolean("npu",false)
    private val strict=prefs.getBoolean("strict",false)
    private val zoom=prefs.getBoolean("zoom",true)
    private var gpu=prefs.getBoolean("gpu",false)
    private val weights=if(prefs.getBoolean("custom",false)) {
        runCatching { TrafficRules.model(context.filesDir).readBytes() }.getOrNull()
            ?.takeIf { it.size.toLong()==TrafficRules.SIZE }
    } else null
    private val custom=weights!=null
    private val network=if(custom) Network(requireNotNull(weights),640,480,useDriver)
        else Network(context.assets.open("lamp.onnx").use { it.readBytes() },256,256,useDriver)
    private fun detector()=ObjectDetector.createFromOptions(context,
        ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("road.tflite")
                .setDelegate(if(gpu) Delegate.GPU else Delegate.CPU).build())
            .setCategoryAllowlist(listOf("traffic light","car","bus","truck"))
            .setScoreThreshold(.28f).setMaxResults(24).build())
    private var mp:ObjectDetector?=null
    private val decision=Decision(way)
    private val lead=Lead()
    private val motion=Motion()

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
    private fun Box.map(b:Box)=Box(x-w/2+b.x*w,y-h/2+b.y*h,w*b.w,h*b.h)
    private fun Bitmap.crop(r:Rect)=Bitmap.createBitmap(this,r.left,r.top,r.width(),r.height())
    private fun validate(frame:Bitmap,lamp:Lamp):Lamp {
        val r=lamp.box.rect(frame.width,frame.height) ?: return lamp.copy(way=Way.OTHER)
        val pixels=frame.patch(r)
        val hue=pixels.dominant()
        if(pixels.clipped() || hue==Hue.OFF || hue!=lamp.hue)
            return lamp.copy(way=Way.OTHER,hue=hue)
        val strip=Rect(r.right,r.top,min(frame.width,r.right+2*r.height()),r.bottom)
        return lamp.copy(seconds=if(strip.isEmpty) null else frame.patch(strip).countdown(hue))
    }

    private fun recognize(frame:Bitmap,housing:Lamp):List<Lamp> {
        val r=housing.box.rect(frame.width,frame.height) ?: return listOf(housing)
        val pixels=frame.patch(r)
        if(pixels.clipped()) return listOf(housing.copy(score=0f))
        val crop=frame.crop(r)
        val bulbs=try { Decode.bulbs(network.read(crop)) } finally { if(crop!==frame) crop.recycle() }
        if(bulbs.isEmpty()) {
            val (hue,dir)=pixels.signal()
            return listOf(housing.copy(hue=hue,way=dir))
        }
        // Same enclosure may contain different directions. Track the enclosure across color changes.
        return bulbs.map {
            val light=validate(frame,it.copy(box=housing.box.map(it.box)))
            light.copy(box=housing.box,score=min(housing.score,it.score))
        }
    }

    private fun detect(b:Bitmap):List<Pair<Box,Pair<String,Float>>> {
        val image=BitmapImageBuilder(b).build()
        try {
            fun run()=(mp ?: detector().also { mp=it }).detect(image)
            val detections=try { run() } catch(e:RuntimeException) {
                if(!gpu) throw e
                gpu=false; mp?.close(); mp=null
                run()
            }
            return detections.detections().mapNotNull { d ->
                val category=d.categories().firstOrNull() ?: return@mapNotNull null
                val r=d.boundingBox()
                Box(r.centerX()/b.width,r.centerY()/b.height,r.width()/b.width,r.height()/b.height) to
                    (category.categoryName() to category.score())
            }
        } finally { image.close() }
    }

    fun read(frame: Bitmap, t: Long): Reading {
        val start=System.nanoTime()
        val w=frame.width; val h=frame.height
        val small=Bitmap.createScaledBitmap(frame,LaneFit.W,LaneFit.H,true)
        val rgb=IntArray(LaneFit.W*LaneFit.H)
        small.getPixels(rgb,0,LaneFit.W,0,0,LaneFit.W,LaneFit.H)
        if(small!==frame) small.recycle()
        val lane=LaneFit.find(rgb)
        val still=motion.estimate(t,IntArray(320) { i ->
            val x=if(i%16<8) i%16+1 else i%16+24
            val c=rgb[(50+i/16*2)*90/100*160+x*4]
            ((c shr 16 and 255)+2*(c shr 8 and 255)+(c and 255))/4
        })
        val candidates=mutableListOf<Lamp>()
        fun scan(tile:Box) {
            val r=tile.rect(w,h) ?: return
            val b=frame.crop(r)
            if(custom) {
                try {
                    Decode.traffic(network.read(b)).forEach { candidates.add(it.copy(box=tile.map(it.box))) }
                } finally { if(b!==frame) b.recycle() }
            } else {
                for((local,cat) in detect(b)) if(cat.first=="traffic light")
                    candidates.add(Lamp(tile.map(local),Hue.OFF,Way.OTHER,cat.second))
            }
        }
        scan(Box(.5f,.365f,1f,.73f))
        if(zoom && still==true && candidates.none { it.score>=.6f && it.box.h>.07f }) {
            scan(Box(.30f,.35f,.60f,.50f))
            scan(Box(.70f,.35f,.60f,.50f))
        }
        val boxes=mergeLights(candidates)
        val lamps=when {
            boxes.size>6 -> listOf(boxes.first().copy(way=Way.OTHER,score=0f))
            custom -> boxes.map { validate(frame,it) }
            else -> boxes.flatMap { recognize(frame,it) }
        }
        val signal=decision.step(t,still,lamps,lane,strict)
        val departed=if(follow) {
            val car=detect(frame.copy(Bitmap.Config.ARGB_8888,false)).filter { (b,c) ->
                c.first!="traffic light" && abs(b.x-.5f)<.13f && b.w>.15f && b.y>.38f
            }.singleOrNull()?.first
            lead.left(t,still,car)
        } else false
        val result=if (departed && signal.cue==null) Result("前车位置变化","前车移动，请注意观察") else signal
        val delegate=if(mp==null) "" else if(gpu) "GPU 委托 · " else "CPU · "
        val name=if(custom) "TrafficRules" else "Autoware"
        return Reading(lamps,result,(System.nanoTime()-start)/1000000,still,lane,
            delegate+name+if(network.requested) " · NNAPI 请求" else " · CPU")
    }
    override fun close() {
        mp?.close()
        network.close()
    }
}
