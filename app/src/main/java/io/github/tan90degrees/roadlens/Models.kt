package io.github.tan90degrees.roadlens

import ai.onnxruntime.*
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.graphics.*
import io.github.tan90degrees.lite.LiteSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet

internal enum class Model(val label:String,val w:Int,val h:Int) {
    ROAD("EfficientDet",320,320), LAMP("Autoware",256,256), TRAFFIC("TrafficRules",640,480)
}

private class OrtRunner(bytes:ByteArray, private val type:Model, nnapi:Boolean):Runner {
    private val env=OrtEnvironment.getEnvironment().also { it.setTelemetry(false) }
    private val input=ByteBuffer.allocateDirect(type.w*type.h*12).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val shape=longArrayOf(1,3,type.h.toLong(),type.w.toLong())
    private val session=OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        if(nnapi) options.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
        env.createSession(bytes,options)
    }
    override fun run(rgb:FloatArray):Array<FloatArray> {
        input.clear()
        for(c in 0..2) for(i in c until rgb.size step 3) input.put(rgb[i])
        input.rewind()
        OnnxTensor.createTensor(env,input,shape).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { outputs ->
                val values=(outputs[0] as OnnxTensor).floatBuffer
                return arrayOf(FloatArray(values.remaining()).also { values.get(it) })
            }
        }
    }
    override fun close()=session.close()
}

private class LiteRunner(context:Context,private val type:Model,backend:Backend,weights:ByteArray?):Runner {
    private val session:LiteSession
    init {
        // LiteRT mmaps the file on creation. Unlink the temporary file even if compilation fails.
        var tmp:File?=null
        try {
            val path=when(type) {
                Model.ROAD -> "road.tflite"
                Model.LAMP -> "lamp.tflite"
                Model.TRAFFIC -> {
                    val graph=context.assets.open("traffic.rlp").use {
                        assembleTraffic(requireNotNull(weights),it)
                    }
                    File.createTempFile("roadlens-",".tflite",context.cacheDir).also {
                        tmp=it
                        it.writeBytes(graph)
                    }.absolutePath
                }
            }
            session=LiteSession(context,path,backend.name)
        } finally { tmp?.delete() }
    }

    override fun run(rgb:FloatArray):Array<FloatArray> {
        val values=session.run(rgb)
        return when(type) {
            Model.TRAFFIC -> arrayOf(Heads.traffic(values.single()))
            Model.LAMP -> values.also { require(it.single().size==48*4096) }
            Model.ROAD -> values.also {
                require(it.size==2 && it.any { t->t.size==19206*90 } && it.any { t->t.size==19206*4 })
            }
        }
    }
    override fun close()=session.close()
}

internal class Network(context:Context,private val type:Model,gpu:Boolean,npu:Boolean,weights:ByteArray?=null,only:Backend?=null):AutoCloseable {
    private val pixels=IntArray(type.w*type.h)
    private val rgb=FloatArray(pixels.size*3)
    private val order=only?.let { listOf(it) } ?: run {
        val allowed=candidates(gpu,npu,type!=Model.ROAD)
        val prefs=context.getSharedPreferences("lens",Context.MODE_PRIVATE)
        if(!prefs.getBoolean("measured",false)) allowed
        else ranked(allowed,allowed.associateWith { prefs.getLong("probe2.$type.$it",0L) })
    }
    private val pipe=Pipeline(type.label,order) { target ->
        if(type!=Model.ROAD && (target==Backend.CPU || target==Backend.NNAPI)) {
            OrtRunner(weights ?: context.assets.open("lamp.onnx").use { it.readBytes() },type,target==Backend.NNAPI)
        } else LiteRunner(context,type,target,weights)
    }
    val report get()=pipe.report

    private val scaled=Bitmap.createBitmap(type.w,type.h,Bitmap.Config.ARGB_8888)
    private val canvas=Canvas(scaled)
    private val paint=Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix=Matrix()
    fun window(b:Bitmap,src:Box)=Window.fit(src,b.width,b.height,type.w,type.h)
    fun read(b:Bitmap, win:Window=window(b,fullImage)):Array<FloatArray> {
        fun bounds(b:Box,w:Int,h:Int)=RectF((b.x-b.w/2)*w,(b.y-b.h/2)*h,(b.x+b.w/2)*w,(b.y+b.h/2)*h)
        val dst=bounds(win.content,type.w,type.h)
        matrix.setRectToRect(bounds(win.src,b.width,b.height),dst,Matrix.ScaleToFit.FILL)
        canvas.drawColor(Color.rgb(114,114,114))
        canvas.save()
        canvas.clipRect(dst)
        canvas.drawBitmap(b,matrix,paint)
        canvas.restore()
        scaled.getPixels(pixels,0,type.w,0,0,type.w,type.h)
        val scale=if(type==Model.ROAD) 1f/127.5f else 1f/255f
        val shift=if(type==Model.ROAD) -1f else 0f
        var k=0
        for(p in pixels) {
            rgb[k++]=(p shr 16 and 255)*scale+shift
            rgb[k++]=(p shr 8 and 255)*scale+shift
            rgb[k++]=(p and 255)*scale+shift
        }
        return pipe.run(rgb)
    }
    override fun close() { pipe.close(); scaled.recycle() }
}

/** No camera or real frames. Only a completed invocation counts as a successful probe. */
internal fun probeModels(context:Context, progress:(String)->Unit) {
    val chip=if(android.os.Build.VERSION.SDK_INT>=31) android.os.Build.SOC_MODEL else android.os.Build.HARDWARE
    val text=StringBuilder("$chip · Android ${android.os.Build.VERSION.RELEASE}\nLiteRT 2.4.2 · 单后端测试")
    val file=TrafficRules.model(context.filesDir)
    val weights=if(file.isFile) file.readBytes() else null
    if(weights==null) text.append("\n未安装 TrafficRules，跳过外置模型")
    val b=Bitmap.createBitmap(320,320,Bitmap.Config.ARGB_8888)
    val samples=IntArray(320*320) { i ->
        Color.rgb((i%320)*255/320,(i/320)*255/320,if(i%41<20) 50 else 200)
    }
    b.setPixels(samples,0,320,0,0,320,320)
    val edit=context.getSharedPreferences("lens",Context.MODE_PRIVATE).edit()
    try {
        for(type in Model.entries) {
            if(type==Model.TRAFFIC && weights==null) continue
            for(target in listOf(Backend.CPU,Backend.GPU,Backend.NPU)) {
                val key="probe2.$type.$target"
                edit.remove(key)
                progress("$text\n正在测试 ${type.label} / $target …")
                try {
                    Network(context,type,false,false,if(type==Model.TRAFFIC) weights else null,target).use { net ->
                        net.read(b)
                        val runs=LongArray(3) {
                            val start=System.nanoTime()
                            val output=net.read(b)
                            val elapsed=System.nanoTime()-start
                            check(output.all { data -> data.isNotEmpty() && data.all { it.isFinite() } })
                            elapsed
                        }
                        val median=runs.sorted()[1]
                        edit.putLong(key,median)
                        text.append("\n✓ ").append(net.report.substringBeforeLast(" · "))
                            .append(" · 中位 ").append(median/1000000).append(" ms")
                    }
                } catch(e:Throwable) {
                    if(e !is Exception && e !is LinkageError) throw e
                    text.append("\n× ").append((e.message ?: e.javaClass.simpleName).take(220))
                }
            }
        }
    } finally { b.recycle() }
    edit.apply()
    progress(text.toString())
}
