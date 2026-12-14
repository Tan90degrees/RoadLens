package io.github.tan90degrees.roadlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlin.math.*

data class Reading(val lamps:List<Lamp>, val result:Result, val ms:Long, val still:Boolean?)

class Vision(context: Context, way: Way, private val follow: Boolean) : AutoCloseable {
    private val detector = ObjectDetector.createFromOptions(context,
        ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("road.tflite").build())
            .setCategoryAllowlist(listOf("traffic light","car","bus","truck"))
            .setScoreThreshold(.28f).setMaxResults(24).build())
    private val decision=Decision(way)
    private val lead=Lead()
    private val motion=Motion()

    private fun Bitmap.patch(r: Rect): Patch {
        val data=IntArray(r.width()*r.height())
        getPixels(data,0,r.width(),r.left,r.top,r.width(),r.height())
        return Patch(r.width(),r.height(),data)
    }

    fun read(frame: Bitmap, t: Long): Reading {
        val start=System.nanoTime()
        val w=frame.width; val h=frame.height
        // Sample both edges below the horizon, excluding the leading vehicle.
        val still=motion.estimate(t,IntArray(320) { i ->
            val x=if(i%16<8) i%16+1 else i%16+24
            val c=frame.getPixel(w*x/40,h*(50+i/16*2)/100)
            ((c shr 16 and 255)+2*(c shr 8 and 255)+(c and 255))/4
        })
        val lamps=mutableListOf<Lamp>()
        val cars=mutableListOf<Box>()
        fun scan(bitmap:Bitmap, offset:Int, lights:Boolean) {
            val image=BitmapImageBuilder(bitmap).build()
            try {
                for (d in detector.detect(image).detections()) {
                    val cat=d.categories().firstOrNull() ?: continue
                    val r=Rect()
                    d.boundingBox().roundOut(r)
                    r.offset(0,offset)
                    if (!r.intersect(0,0,w,h) || r.width()<4 || r.height()<4) continue
                    val box=Box(r.exactCenterX()/w,r.exactCenterY()/h,r.width().toFloat()/w,r.height().toFloat()/h)
                    if (cat.categoryName()=="traffic light") {
                        if (!lights || box.y>.73f) continue
                        val (color,dir)=frame.patch(r).signal()
                        val strip=Rect(r.right,r.top,min(w,r.right+2*r.height()),r.bottom)
                        val seconds=if(!strip.isEmpty && color!=Hue.OFF) frame.patch(strip).countdown(color) else null
                        lamps.add(Lamp(box,color,dir,cat.score(),seconds))
                    } else if (!lights && abs(box.x-.5f)<.13f && box.w>.15f && box.y>.38f) cars.add(box)
                }
            } finally { image.close() }
        }
        val top=Bitmap.createBitmap(frame,0,0,w,(h*.73).toInt())
        try { scan(top,0,true) } finally { top.recycle() }
        if (follow) scan(frame,0,false)
        val signal=decision.step(t,still,lamps)
        val departed=follow && lead.left(t,still,cars.singleOrNull())
        val result=if (departed && signal.cue==null) Result("前车位置变化","前车移动，请注意观察") else signal
        return Reading(lamps,result,(System.nanoTime()-start)/1000000,still)
    }
    override fun close() = detector.close()
}
