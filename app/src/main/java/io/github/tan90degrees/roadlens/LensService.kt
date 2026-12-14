package io.github.tan90degrees.roadlens

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.media.*
import android.os.*
import android.speech.tts.TextToSpeech
import android.util.Size
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min

data class Screen(val message:String="等待启动", val frame:Bitmap?=null, val reading:Reading?=null)
object Monitor {
    val live=MutableStateFlow(false)
    val view=MutableStateFlow(Screen())
    @Volatile var visible=false
}

fun thumbnail(b:Bitmap):Bitmap {
    val scale=min(1f,720f/maxOf(b.width,b.height))
    return if(scale==1f) b.copy(Bitmap.Config.ARGB_8888,false)
        else Bitmap.createScaledBitmap(b,(scale*b.width).toInt(),(scale*b.height).toInt(),true)
}

class LensService:LifecycleService() {
    private val worker=Executors.newSingleThreadExecutor()
    private val main=Handler(Looper.getMainLooper())
    private var vision:Vision?=null
    private var camera:ProcessCameraProvider?=null
    private var tts:TextToSpeech?=null
    private var spoken=false
    private var tone:ToneGenerator?=null
    @Volatile private var closed=false
    private var last=-1000L
    private var interval=125L

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        super.onStartCommand(intent,flags,startId)
        if (intent?.action=="stop" || intent==null) { stopSelf(); return START_NOT_STICKY }
        if (Monitor.live.value) return START_NOT_STICKY
        try {
            check(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)
            val manager=getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("camera","识别服务",NotificationManager.IMPORTANCE_LOW))
            val stop=PendingIntent.getService(this,1,Intent(this,javaClass).setAction("stop"),PendingIntent.FLAG_IMMUTABLE)
            val open=PendingIntent.getActivity(this,2,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
            startForeground(1,Notification.Builder(this,"camera").setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("RoadLens · 视觉观察中").setContentIntent(open)
                .setOngoing(true).addAction(Notification.Action.Builder(null,"停止",stop).build()).build())
            Monitor.live.value=true
            val way=Way.valueOf(intent.getStringExtra("way") ?: "UP")
            val follow=intent.getBooleanExtra("lead",false)
            Monitor.view.value=Screen("正在启动相机")
            tone=runCatching { ToneGenerator(AudioManager.STREAM_MUSIC,75) }.getOrNull()
            if(intent.getBooleanExtra("voice",false)) {
                tts=TextToSpeech(this) { status ->
                    main.post {
                        val local=tts?.voices?.firstOrNull { !it.isNetworkConnectionRequired && it.locale.language==Locale.CHINESE.language }
                        if (!closed && status==TextToSpeech.SUCCESS && local!=null)
                            spoken=tts?.setVoice(local)==TextToSpeech.SUCCESS
                    }
                }
            }
            val future=ProcessCameraProvider.getInstance(this)
            future.addListener({
                if (!closed) try {
                    val provider=future.get()
                    camera=provider
                    @Suppress("DEPRECATION")
                    val analysis=ImageAnalysis.Builder().setTargetResolution(Size(1920,1080))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                    analysis.setAnalyzer(worker) { proxy ->
                        try {
                            if(!closed) analyze(proxy,way,follow)
                        } catch(e:Exception) { fail(e) } finally { proxy.close() }
                    }
                    val cam=provider.bindToLifecycle(this,CameraSelector.DEFAULT_BACK_CAMERA,analysis)
                    val exposure=cam.cameraInfo.exposureState
                    if(getSharedPreferences("lens",MODE_PRIVATE).getBoolean("night",false) &&
                        exposure.isExposureCompensationSupported && exposure.exposureCompensationRange.lower<0) {
                        val step=exposure.exposureCompensationStep.toFloat()
                        if(step>0) cam.cameraControl.setExposureCompensationIndex(
                            (-.7f/step).toInt().coerceIn(exposure.exposureCompensationRange.lower,-1))
                    }
                    cam.cameraInfo.cameraState.observe(this) {
                        if(it.error!=null) fail(IllegalStateException("相机不可用，错误码 "+it.error?.code))
                    }
                } catch(e:Exception) { fail(e) }
            },ContextCompat.getMainExecutor(this))
        } catch(e:Exception) { fail(e) }
        return START_NOT_STICKY
    }

    private fun fail(e:Exception) {
        main.post {
            if (!closed) {
                Monitor.view.value=Screen("识别中止 · "+(e.message ?: e.javaClass.simpleName))
                stopSelf()
            }
        }
    }

    private fun analyze(proxy:ImageProxy,way:Way,follow:Boolean) {
        val t=SystemClock.elapsedRealtime()
        if(t-last<interval) return
        last=t
        val heat=getSystemService(PowerManager::class.java).currentThermalStatus
        if(heat>=PowerManager.THERMAL_STATUS_CRITICAL) error("设备过热")
        val engine=vision ?: Vision(this,way,follow).also { vision=it }
        val raw=proxy.toBitmap()
        val degrees=proxy.imageInfo.rotationDegrees
        val frame=if(degrees==0) raw else Bitmap.createBitmap(raw,0,0,raw.width,raw.height,
            Matrix().apply { postRotate(degrees.toFloat()) },true)
        try {
            val preview=if(Monitor.visible) thumbnail(frame) else null
            val reading=engine.read(frame,t)
            interval=when {
                heat>=PowerManager.THERMAL_STATUS_SEVERE -> 350L
                reading.still==false -> 250L
                else -> 100L
            }
            main.post {
                if(!closed) {
                    Monitor.view.value=Screen(way.label+" · "+reading.result.status,preview,reading)
                    reading.result.cue?.takeIf { SystemClock.elapsedRealtime()-t<500 }?.let {
                        if(!spoken || tts?.speak(it,TextToSpeech.QUEUE_FLUSH,null,"cue")!=TextToSpeech.SUCCESS)
                            tone?.startTone(if(it.startsWith("前车")) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_BEEP2,400)
                    }
                }
            }
        } finally { frame.recycle(); if(raw!==frame) raw.recycle() }
    }

    override fun onDestroy() {
        closed=true
        camera?.unbindAll()
        worker.execute { vision?.close() }
        worker.shutdown()
        tts?.stop(); tts?.shutdown(); tone?.release()
        Monitor.live.value=false
        if (Monitor.view.value.reading!=null) Monitor.view.value=Screen("观察已停止")
        super.onDestroy()
    }
}
