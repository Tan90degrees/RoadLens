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
import android.util.Rational
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.lifecycle.Observer
import android.view.Surface
import androidx.camera.core.*
import androidx.camera.core.Camera
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min

internal data class Screen(val message:String="等待启动", val frame:Bitmap?=null, val reading:Reading?=null,val ratio:Float=0f,val captured:Long=0L,
    val roadScene:RoadScene?=null)
internal object Monitor {
    val live=MutableStateFlow(false)
    val view=MutableStateFlow(Screen())
    val camera=MutableStateFlow(CameraStatus())
    var commands:CameraCommands?=null
    var layout:CameraLayout?=null
        set(value) {
            if(field==value) return
            field=value
            commands?.layoutChanged()
        }
    // Only the UI thread touches these references. Release on composition disposal.
    var surface:Preview.SurfaceProvider?=null
        set(value) { field=value; stream?.setSurfaceProvider(value) }
    var stream:Preview?=null
        set(value) {
            field?.setSurfaceProvider(null)
            field=value
            value?.setSurfaceProvider(surface)
        }
}

fun thumbnail(b:Bitmap):Bitmap {
    val scale=min(1f,720f/maxOf(b.width,b.height))
    return if(scale==1f) b.copy(Bitmap.Config.ARGB_8888,false)
        else Bitmap.createScaledBitmap(b,(scale*b.width).toInt(),(scale*b.height).toInt(),true)
}

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class LensService:LifecycleService(),CameraCommands {
    private val worker=Executors.newSingleThreadExecutor()
    private val main=Handler(Looper.getMainLooper())
    private var vision:Vision?=null
    private var camera:ProcessCameraProvider?=null
    private var tts:TextToSpeech?=null
    private var spoken=false
    private var audio=false
    private var tone:ToneGenerator?=null
    @Volatile private var closed=false
    private var last=-1000L
    private var interval=80L
    private var meter=AnalysisMeter()
    private val gate=SceneGate()
    @Volatile private var binding=0L
    private var analyzedSerial=-1L
    private var bound:Camera?=null
    private var choice=autoLens
    private var layout:CameraLayout?=null
    private var way=Way.UP
    private var follow=false
    private val prefs by lazy { getSharedPreferences("lens",MODE_PRIVATE) }
    private var zoomObserver:Observer<ZoomState>?=null
    private var cameraObserver:Observer<CameraState>?=null
    private var zoomIntent=0L
    private var zoomAwaiting=false
    private var physicalReported:String?=null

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
            way=Way.valueOf(intent.getStringExtra("way") ?: "UP")
            follow=intent.getBooleanExtra("lead",false)
            Monitor.commands=this
            Monitor.camera.value=CameraStatus(key=prefs.getString("camera.lens",AUTO_CAMERA) ?: AUTO_CAMERA)
            Monitor.view.value=Screen("正在启动相机")
            audio=prefs.getBoolean("fusion.audio",false)
            if(audio) tone=runCatching { ToneGenerator(AudioManager.STREAM_MUSIC,75) }.getOrNull()
            if(audio && intent.getBooleanExtra("voice",false)) {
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
                    val key=prefs.getString("camera.lens",AUTO_CAMERA)
                    val selected=lensCatalog(this).firstOrNull { it.key==key } ?: autoLens
                    bindWithRecovery(selected,if(selected.key!=key) "保存的镜头已不可用，已恢复自动" else null)
                } catch(e:Exception) { fail(e) }
            },ContextCompat.getMainExecutor(this))
        } catch(e:Exception) { fail(e) }
        return START_NOT_STICKY
    }

    private fun currentLayout():CameraLayout {
        Monitor.layout?.let { return it }
        val display=getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY)
        return CameraLayout(display?.rotation ?: Surface.ROTATION_0,
            resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE)
    }

    private fun detach() {
        binding++
        zoomIntent++
        zoomAwaiting=false
        gate.begin()
        bound?.let { cam ->
            zoomObserver?.let { cam.cameraInfo.zoomState.removeObserver(it) }
            cameraObserver?.let { cam.cameraInfo.cameraState.removeObserver(it) }
        }
        zoomObserver=null; cameraObserver=null
        bound=null
        Monitor.stream=null
        camera?.unbindAll()
    }

    private fun invalidate(message:String) {
        gate.begin()
        Monitor.view.value=Screen(message)
        tts?.stop()
        tone?.stopTone()
    }

    override fun select(key:String) {
        if(closed || camera==null || bound==null || !Monitor.camera.value.ready) return
        val selected=lensCatalog(this).firstOrNull { it.key==key }
        if(selected==null) {
            Monitor.camera.value=Monitor.camera.value.copy(notice="系统不再提供该镜头")
            return
        }
        if(selected.key!=choice.key) bindWithRecovery(selected)
    }

    override fun layoutChanged() {
        if(!closed && camera!=null && layout!=currentLayout()) bindWithRecovery(choice)
    }

    private fun bindWithRecovery(selected:LensOption, notice:String?=null) {
        try { bind(selected,notice) }
        catch(e:Exception) {
            val why="无法使用 ${selected.label} · ${e.message ?: e.javaClass.simpleName}"
            val fallback=autoLens
            if(selected.key!=fallback.key) {
                try { bind(fallback,"$why；已恢复 ${fallback.label}"); return }
                catch(_:Exception) { }
            }
            fail(IllegalStateException(why,e))
        }
    }

    private fun bind(selected:LensOption,notice:String?) {
        val provider=requireNotNull(camera)
        invalidate("正在切换相机 · "+selected.label)
        detach()
        val newLayout=currentLayout()
        val token=binding
        layout=newLayout
        Monitor.camera.value=CameraStatus(key=selected.key,pending=true,notice=notice)
        // Same viewport, rotation and physical stream for preview and analysis.
        val viewport=ViewPort.Builder(if(newLayout.landscape) Rational(16,9) else Rational(9,16),newLayout.rotation)
            .setScaleType(ViewPort.FILL_CENTER).build()
        val previewBuilder=Preview.Builder().setTargetRotation(newLayout.rotation)
        @Suppress("DEPRECATION")
        val analysisBuilder=ImageAnalysis.Builder().setTargetRotation(newLayout.rotation)
            .setTargetResolution(if(newLayout.landscape) Size(1920,1080) else Size(1080,1920))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        val previewInterop=Camera2Interop.Extender(previewBuilder)
        val analysisInterop=Camera2Interop.Extender(analysisBuilder)
        selected.physicalId?.let {
            previewInterop.setPhysicalCameraId(it)
            analysisInterop.setPhysicalCameraId(it)
        }
        physicalReported=null
        // A logical camera can switch sensor internally while zooming. The metadata is
        // advisory; it is not proof of which sensor produced a pinned output stream.
        analysisInterop.setSessionCaptureCallback(object:CameraCaptureSession.CaptureCallback() {
            private var seen:String?=null
            override fun onCaptureCompleted(session:CameraCaptureSession,request:CaptureRequest,result:TotalCaptureResult) {
                val id=if(selected.physicalId!=null) {
                    // A physical capture result is positive evidence for this requested sensor.
                    selected.physicalId.takeIf { result.physicalCameraResults.containsKey(it) }
                } else result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                if(id==null) return
                if(id==seen) return
                seen=id
                main.post {
                    if(closed || binding!=token) return@post
                    val old=physicalReported
                    physicalReported=id
                    if(old!=null && old!=id && !zoomAwaiting) {
                        gate.settling(SystemClock.elapsedRealtime())
                        Monitor.view.value=Screen("镜头视场已变化，重新确认")
                        tts?.stop(); tone?.stopTone()
                    }
                    Monitor.camera.value=Monitor.camera.value.copy(observedPhysical=id)
                }
            }
        })
        val preview=previewBuilder.build()
        val analysis=analysisBuilder.build()
        analysis.setAnalyzer(worker) { proxy ->
            try {
                if(!closed && binding==token) analyze(proxy,token)
            } catch(e:Exception) { if(binding==token) fail(e,token) } finally { proxy.close() }
        }
        val selector=selected.cameraId?.let { id ->
            CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_BACK)
                .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId==id } }
                .build()
        } ?: CameraSelector.DEFAULT_BACK_CAMERA
        val group=UseCaseGroup.Builder().setViewPort(viewport).addUseCase(preview).addUseCase(analysis).build()
        val cam=provider.bindToLifecycle(this,selector,group)
        choice=selected
        bound=cam
        Monitor.stream=preview
        prefs.edit().putString("camera.lens",selected.key).apply()
        val exposure=cam.cameraInfo.exposureState
        if(prefs.getBoolean("night",false) && exposure.isExposureCompensationSupported && exposure.exposureCompensationRange.lower<0) {
            val step=exposure.exposureCompensationStep.toFloat()
            if(step>0) cam.cameraControl.setExposureCompensationIndex(
                (-.7f/step).toInt().coerceIn(exposure.exposureCompensationRange.lower,-1))
        }
        // Report only actual driver range; physical streams can have device-specific zoom behavior.
        fun range(state:ZoomState?)=ZoomRange.reported(state?.minZoomRatio ?: 1f,state?.maxZoomRatio ?: 1f,selected.physicalId!=null)
        val initial=cam.cameraInfo.zoomState.value
        val limits=range(initial)
        Monitor.camera.value=CameraStatus(selected.key,true,limits,initial?.zoomRatio ?: 1f,true,notice=notice,boundCameraId=Camera2CameraInfo.from(cam.cameraInfo).cameraId)
        zoomObserver=Observer { state ->
            if(binding==token && !closed) {
                val current=Monitor.camera.value
                Monitor.camera.value=current.copy(range=range(state),zoom=state.zoomRatio)
            }
        }
        cam.cameraInfo.zoomState.observe(this,requireNotNull(zoomObserver))
        cameraObserver=Observer { state ->
            val error=state.error ?: return@Observer
            if(binding!=token || closed) return@Observer
            // Avoid rebinding inside a LiveData callback.
            main.post {
                if(binding!=token || closed) return@post
                if(choice.key!=AUTO_CAMERA) bindWithRecovery(autoLens,"镜头 ${choice.label} 打开失败（${error.code}），已恢复自动")
                else fail(IllegalStateException("相机不可用，错误码 ${error.code}"),token)
            }
        }
        cam.cameraInfo.cameraState.observe(this,requireNotNull(cameraObserver))
        applyZoom(limits.clamp(prefs.getFloat("camera.zoom.${selected.key}",1f)),true)
    }

    override fun zoom(value:Float) { applyZoom(value,false) }

    private fun applyZoom(value:Float,initial:Boolean) {
        val cam=bound ?: return
        if(closed) return
        val status=Monitor.camera.value
        val target=status.range.clamp(value)
        if(!initial && !status.pending && gate.accepts(gate.state.serial,SystemClock.elapsedRealtime()) && kotlin.math.abs(target-status.zoom)<.001f) return
        val ticket=++zoomIntent
        zoomAwaiting=true
        val token=binding
        invalidate("正在调整视场 · "+zoomLabel(target))
        val serial=gate.state.serial
        Monitor.camera.value=status.copy(pending=true)
        fun complete(error:String?) {
            if(closed || token!=binding || ticket!=zoomIntent) return
            zoomAwaiting=false
            val actual=cam.cameraInfo.zoomState.value?.zoomRatio ?: status.zoom
            if(error==null) prefs.edit().putFloat("camera.zoom.${choice.key}",target).apply()
            Monitor.camera.value=Monitor.camera.value.copy(zoom=actual,pending=false,
                notice=error ?: (if(initial) status.notice else null))
            gate.finish(serial,SystemClock.elapsedRealtime())
            Monitor.view.value=Screen(if(error==null) "重新确认信号灯" else error)
        }
        if(status.range.min==status.range.max) {
            complete(null); return
        }
        try {
            val future=cam.cameraControl.setZoomRatio(target)
            main.postDelayed({
                if(!closed && binding==token && zoomIntent==ticket && Monitor.camera.value.pending) {
                    // Keep analysis blocked if the driver does not acknowledge the request.
                    Monitor.camera.value=Monitor.camera.value.copy(pending=false,
                        notice="相机变焦未确认，请重新调整或切换镜头")
                    Monitor.view.value=Screen("等待相机确认变焦")
                }
            },3000)
            future.addListener({
                val error=runCatching { future.get() }.exceptionOrNull()
                complete(error?.let { "变焦未生效 · ${it.cause?.message ?: it.message}" })
            },ContextCompat.getMainExecutor(this))
        } catch(e:Exception) { complete("变焦未生效 · ${e.message}") }
    }

    private fun fail(e:Exception,token:Long=binding) {
        main.post {
            if (!closed && binding==token) {
                Monitor.view.value=Screen("识别中止 · "+(e.message ?: e.javaClass.simpleName))
                stopSelf()
            }
        }
    }

    private fun analyze(proxy:ImageProxy,token:Long) {
        val t=SystemClock.elapsedRealtime()
        val serial=gate.state.serial
        if(!gate.accepts(serial,t) || binding!=token) return
        if(analyzedSerial!=serial) {
            vision?.resetGeometry()
            analyzedSerial=serial
            last=-1000L
            meter=AnalysisMeter()
        }
        if(t-last<interval) return
        last=t
        val heat=getSystemService(PowerManager::class.java).currentThermalStatus
        if(heat>=PowerManager.THERMAL_STATUS_CRITICAL) error("设备过热")
        val engine=vision ?: Vision(this,way,follow).also { vision=it }
        val raw=proxy.toBitmap()
        val degrees=proxy.imageInfo.rotationDegrees
        val area=proxy.cropRect
        val frame=Bitmap.createBitmap(raw,area.left,area.top,area.width(),area.height(),
            Matrix().apply { postRotate(degrees.toFloat()) },true)
        try {
            val ratio=frame.width.toFloat()/frame.height
            val result=engine.read(frame,t)
            val timing=meter.record(t,SystemClock.elapsedRealtime())
            val reading=result.copy(engine=timing+"\n"+result.engine)
            interval=when {
                heat>=PowerManager.THERMAL_STATUS_SEVERE -> 350L
                reading.still==false -> 140L
                else -> 65L
            }
            main.post {
                if(!closed && binding==token && gate.accepts(serial,SystemClock.elapsedRealtime())) {
                    Monitor.view.value=Screen(way.label+" · "+reading.result.status,null,reading,ratio,t)
                    reading.result.cue?.takeIf { audio && SystemClock.elapsedRealtime()-t<500 }?.let {
                        if(!spoken || tts?.speak(it,TextToSpeech.QUEUE_FLUSH,null,"cue")!=TextToSpeech.SUCCESS)
                            tone?.startTone(if(it.contains("前车")) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_BEEP2,400)
                    }
                }
            }
        } finally { frame.recycle(); if(raw!==frame) raw.recycle() }
    }

    override fun onDestroy() {
        closed=true
        Monitor.commands=null
        detach()
        Monitor.camera.value=CameraStatus(key=prefs.getString("camera.lens",AUTO_CAMERA) ?: AUTO_CAMERA)
        worker.execute { vision?.close() }
        worker.shutdown()
        tts?.stop(); tts?.shutdown(); tone?.release()
        Monitor.live.value=false
        if (Monitor.view.value.reading!=null) Monitor.view.value=Screen("观察已停止")
        super.onDestroy()
    }
}
