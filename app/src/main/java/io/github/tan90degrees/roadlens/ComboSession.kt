package io.github.tan90degrees.roadlens

import ai.onnxruntime.*
import android.graphics.*
import android.util.Half
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Read-only replay experiment. No app alert state or live camera dependency. */
internal class ComboSession(model:File, horizontalFov:Int):AutoCloseable {
    private val env=OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    private val focal=(.5/tan(Math.toRadians(horizontalFov.coerceIn(45,100)*.5))).toFloat()
    private val half=ShortArray(256) { Half.toHalf(it.toFloat()) }
    private val history=ShortArray(ComboLayout.HISTORY)
    private val regular=ShortArray(2*ComboLayout.FRAME)
    private val wide=ShortArray(regular.size)
    private val scratch=Bitmap.createBitmap(512,256,Bitmap.Config.ARGB_8888)
    private val pixels=IntArray(512*256)
    private val canvas=Canvas(scratch)
    private val paint=Paint(Paint.FILTER_BITMAP_FLAG)
    private val calibration=RoadCalibration()
    private val road=Bitmap.createBitmap(160,90,Bitmap.Config.ARGB_8888)
    private val small=Canvas(road)
    private val rgb=IntArray(160*90)
    private var last=-1L
    private var width=0
    private var height=0
    private var previous:VanishingPoint?=null
    private val buffers=mutableMapOf<String,java.nio.ShortBuffer>()
    private val inputs=mutableMapOf<String,OnnxTensor>()
    private val session=OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        env.createSession(model.absolutePath,options)
    }

    init {
        try {
            fun input(name:String,vararg dims:Long) {
                val info=session.inputInfo.getValue(name).info as TensorInfo
                require(info.type==OnnxJavaType.FLOAT16 && info.shape.contentEquals(dims))
                val size=dims.reduce(Long::times).toInt()
                val buf=ByteBuffer.allocateDirect(size*2).order(ByteOrder.nativeOrder()).asShortBuffer()
                buffers[name]=buf
                inputs[name]=OnnxTensor.createTensor(env,buf,dims,OnnxJavaType.FLOAT16)
            }
            input("input_imgs",1,12,128,256)
            input("big_input_imgs",1,12,128,256)
            input("features_buffer",1,99,128)
            input("traffic_convention",1,2)
            input("nav_features",1,256)
            input("desire",1,100,8)
            buffers.getValue("traffic_convention").put(0,half[1])
        } catch(e:Exception) { close(); throw e }
    }

    private fun put(name:String,data:ShortArray) {
        val b=buffers.getValue(name)
        b.rewind()
        b.put(data)
        b.rewind()
    }

    fun read(frame:Bitmap,t:Long):RoadScene {
        small.drawBitmap(frame,null,Rect(0,0,160,90),paint)
        road.getPixels(rgb,0,160,0,0,160,90)
        calibration.observe(t,LaneFit.find(rgb))
        val align=calibration.stable
        val origin=align ?: VanishingPoint(.5f,.45f)
        val prev=previous
        val first=last<0 || t-last!=50L || width!=frame.width || height!=frame.height ||
            prev==null || abs(origin.center-prev.center)>.03f || abs(origin.horizon-prev.horizon)>.03f
        if(first) history.fill(0)
        width=frame.width
        height=frame.height
        fun view(data:ShortArray,fl:Float,cy:Float,name:String) {
            val scale=fl/(focal*width)
            val left=256f-origin.center*width*scale
            val top=cy-origin.horizon*height*scale
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(frame,null,RectF(left,top,left+width*scale,top+height*scale),paint)
            scratch.getPixels(pixels,0,512,0,0,512,256)
            ComboLayout.pack(pixels,data,half,first)
            put(name,data)
        }
        view(regular,910f,47.6f,"input_imgs")
        view(wide,455f,151.8f,"big_input_imgs")
        put("features_buffer",history)
        return session.run(inputs).use { outputs ->
            val raw=(outputs[0] as OnnxTensor).byteBuffer.order(ByteOrder.nativeOrder()).asShortBuffer()
            require(raw.remaining()==ComboLayout.OUTPUT)
            val bits=ShortArray(ComboLayout.OUTPUT)
            raw.get(bits)
            val scene=decodeRoad(FloatArray(bits.size){ Half.toFloat(bits[it]) },align,width.toFloat()/height,focal)
            ComboLayout.advance(history,bits)
            previous=origin
            last=t
            scene
        }
    }

    override fun close() {
        inputs.values.forEach { it.close() }
        session.close()
        scratch.recycle()
        road.recycle()
    }
}
