package io.github.tan90degrees.roadlens

import ai.onnxruntime.*
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.EnumSet

object TrafficRules {
    const val SHA="a730d7ef1db25a32ca10841e5ef9cf748ba6d4559af8d58f016d1ef4988fd5a5"
    fun model(context:Context)=File(context.filesDir,"traffic-v2.onnx")
    fun install(context:Context,uri:Uri) {
        val tmp=File.createTempFile("import",".onnx",context.filesDir)
        try {
            val digest=MessageDigest.getInstance("SHA-256")
            context.contentResolver.openInputStream(uri)!!.use { input ->
                tmp.outputStream().use { file ->
                    val block=ByteArray(65536)
                    var total=0
                    while(true) {
                        val count=input.read(block)
                        if(count<0) break
                        total+=count
                        require(total<12582912)
                        digest.update(block,0,count)
                        file.write(block,0,count)
                    }
                }
            }
            require(digest.digest().joinToString("") { "%02x".format(it) }==SHA)
            check(tmp.renameTo(model(context)))
        } finally { tmp.delete() }
    }
}

// Sessions belong to one analysis worker. Never infer hardware placement from session creation.
class Network(private val bytes:ByteArray,private val w:Int,private val h:Int,accelerate:Boolean):AutoCloseable {
    private val env=OrtEnvironment.getEnvironment()
    private val input=ByteBuffer.allocateDirect(w*h*12).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val pixels=IntArray(w*h)
    private val shape=longArrayOf(1,3,h.toLong(),w.toLong())
    var requested=accelerate
        private set
    private fun open(useDriver:Boolean):OrtSession = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        if(useDriver) options.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
        env.createSession(bytes,options)
    }
    private var session=try { open(requested) } catch(e:OrtException) {
        if(!requested) throw e
        requested=false
        open(false)
    }
    private fun infer():FloatArray {
        input.rewind()
        OnnxTensor.createTensor(env,input,shape).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { outputs ->
                val values=(outputs[0] as OnnxTensor).floatBuffer
                return FloatArray(values.remaining()).also { values.get(it) }
            }
        }
    }
    fun read(b:Bitmap):FloatArray {
        val scaled=Bitmap.createScaledBitmap(b,w,h,true)
        scaled.getPixels(pixels,0,w,0,0,w,h)
        if(scaled!==b) scaled.recycle()
        input.clear()
        for(channel in 2 downTo 0) for(p in pixels) input.put(((p shr (8*channel)) and 255)/255f)
        return try { infer() } catch(e:OrtException) {
            if(!requested) throw e
            requested=false
            session.close()
            session=open(false)
            infer()
        }
    }
    override fun close()=session.close()
}
