package io.github.tan90degrees.roadlens

import android.Manifest
import androidx.camera.view.PreviewView
import androidx.compose.ui.viewinterop.AndroidView
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface as AndroidSurface
import androidx.compose.ui.platform.LocalConfiguration
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

private val mint=Color(0xFF62E6C0)
private val panel=Color(0xFF15232E)
private val muted=Color(0xFFA2B5C4)
private fun Hue.tint()=when(this) {
    Hue.GREEN->mint
    Hue.YELLOW->Color(0xFFFFCE68)
    Hue.RED->Color(0xFFFF7676)
    else->muted
}

class MainActivity:ComponentActivity() {
    private var lenses by mutableStateOf(listOf(autoLens))
    private val layoutChange=Runnable { publishLayout() }
    private val displayListener=object:DisplayManager.DisplayListener {
        override fun onDisplayAdded(id:Int) {}
        override fun onDisplayRemoved(id:Int) {}
        override fun onDisplayChanged(id:Int) {
            if(id==Display.DEFAULT_DISPLAY) { publishLayout(); scheduleLayout() }
        }
    }
    private fun scheduleLayout() {
        window.decorView.removeCallbacks(layoutChange)
        window.decorView.postDelayed(layoutChange,120)
    }
    private fun publishLayout() {
        val display=getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        Monitor.layout=CameraLayout(display?.rotation ?: AndroidSurface.ROTATION_0,
            resources.configuration.orientation==Configuration.ORIENTATION_LANDSCAPE)
    }
    override fun onStart() {
        super.onStart()
        lenses=lensCatalog(this)
        publishLayout()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener,null)
    }
    override fun onStop() {
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        window.decorView.removeCallbacks(layoutChange)
        super.onStop()
    }
    override fun onConfigurationChanged(newConfig:Configuration) {
        super.onConfigurationChanged(newConfig)
        // Stop publishing old geometry immediately, then coalesce display/config callbacks.
        publishLayout()
        scheduleLayout()
    }
    private fun orient(mode:String) {
        requestedOrientation=when(mode) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        orient(getSharedPreferences("lens",MODE_PRIVATE).getString("camera.orientation","auto") ?: "auto")
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(primary=mint,background=Color(0xFF091219))) {
                Surface(Modifier.fillMaxSize()) { Dashboard() }
            }
        }
    }

    @Composable private fun Dashboard() {
        val prefs=remember { getSharedPreferences("lens",MODE_PRIVATE) }
        var way by remember { mutableStateOf(Way.valueOf(prefs.getString("way","UP")!!)) }
        var lead by remember { mutableStateOf(prefs.getBoolean("lead",false)) }
        var audio by remember { mutableStateOf(prefs.getBoolean("fusion.audio",false)) }
        var voice by remember { mutableStateOf(prefs.getBoolean("voice",false)) }
        val active by Monitor.live.collectAsState()
        val camera by Monitor.camera.collectAsState()
        val landscape=LocalConfiguration.current.orientation==Configuration.ORIENTATION_LANDSCAPE
        var orientation by remember { mutableStateOf(prefs.getString("camera.orientation","auto") ?: "auto") }
        var savedLens by remember { mutableStateOf(prefs.getString("camera.lens",AUTO_CAMERA) ?: AUTO_CAMERA) }
        LaunchedEffect(active,camera.key) {
            savedLens=prefs.getString("camera.lens",AUTO_CAMERA) ?: AUTO_CAMERA
        }
        val screen by Monitor.view.collectAsState()
        val scope=rememberCoroutineScope()
        var replay by remember { mutableStateOf<Job?>(null) }
        val manager=(application as RoadLensApp).models
        val model by manager.state.collectAsState()
        val roads by (application as RoadLensApp).roads.state.collectAsState()
        var fov by remember { mutableIntStateOf(prefs.getInt("fov",75)) }
        var managing by rememberSaveable { mutableStateOf(false) }
        var options by remember { mutableStateOf(false) }
        var testing by remember { mutableStateOf(false) }
        var diagnostics by rememberSaveable { mutableStateOf("") }
        val busy=active || replay!=null || testing
        val service=Intent(this,LensService::class.java)
        fun begin() {
            publishLayout()
            startForegroundService(service.putExtra("way",way.name).putExtra("lead",lead).putExtra("voice",voice))
        }
        val grant=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if(it) { lenses=lensCatalog(this); begin() } else Monitor.view.value=Screen("需要相机权限，仍可回放视频")
        }
        val video=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if(uri!=null && !busy) replay=scope.launch {
                try { play(uri,way,lead) }
                catch(e:CancellationException) { Monitor.view.value=Screen("回放已停止"); throw e }
                catch(e:Exception) { Monitor.view.value=Screen("回放失败 · "+e.message) }
                finally { replay=null }
            }
        }
        val roadVideo=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if(uri!=null && !busy && roads.idle && roads.enabled) replay=scope.launch {
                try { replayRoad(uri,fov) }
                catch(e:CancellationException) { Monitor.view.value=Screen("道路回放已停止"); throw e }
                catch(e:Exception) { Monitor.view.value=Screen("道路回放失败 · "+e.message) }
                finally { replay=null }
            }
        }
        if(managing) {
            ModelCenter(manager,model,busy) { managing=false }
            return
        }
        @Composable fun Controls() {
            Button(enabled=!testing,onClick={
                when {
                    active -> stopService(service)
                    replay!=null -> replay?.cancel()
                    checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED -> begin()
                    else -> grant.launch(Manifest.permission.CAMERA)
                }
            },modifier=Modifier.fillMaxWidth().height(54.dp)) { Text(if(testing) "自检中" else if(busy) "停止" else "启动相机") }
            LensControls(lenses,if(active) camera.key else savedLens,active,camera,
                enabled=!busy || (active && camera.ready && !camera.pending),
                choose={ key ->
                    if(active) Monitor.commands?.select(key)
                    else {
                        savedLens=key
                        prefs.edit().putString("camera.lens",key).apply()
                    }
                },zoom={ Monitor.commands?.zoom(it) })
        }
        @Composable fun Settings() {
            OutlinedButton({ managing=true },Modifier.fillMaxWidth()) {
                Text("模型管理",Modifier.weight(1f))
                Text(when {
                    model.phase==Phase.FETCHING -> "下载中 ${model.bytes*100/TrafficRules.SIZE}%"
                    !model.idle -> "处理中"
                    model.enabled -> "TrafficRules"
                    model.bytes>0 -> "已暂停"
                    else -> "内置模型"
                }+"   ›")
            }
            OutlinedButton(enabled=!busy && model.idle,modifier=Modifier.fillMaxWidth(),onClick={
                testing=true
                scope.launch {
                    try {
                        withContext(Dispatchers.Default) {
                            probeModels(applicationContext) { line ->
                                runOnUiThread { diagnostics=line }
                            }
                        }
                    } catch(e:Exception) {
                        diagnostics="自检中断 · "+e.message
                    } finally { testing=false }
                }
            }) { Text(if(testing) "硬件自检中…" else "GPU / NPU 硬件自检") }
            if(diagnostics.isNotEmpty()) {
                Text(diagnostics,color=muted,fontSize=13.sp)
                Row {
                    TextButton({
                        getSystemService(android.content.ClipboardManager::class.java)
                            .setPrimaryClip(android.content.ClipData.newPlainText("RoadLens", diagnostics))
                    }) { Text("复制报告") }
                    if(!testing) TextButton({ diagnostics="" }) { Text("收起") }
                }
            }
            HorizontalDivider()
            Text("关注灯型",color=muted)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Way.entries.dropLast(1).forEach { item ->
                    FilterChip(selected=item==way, enabled=!busy,
                        onClick={ way=item; prefs.edit().putString("way",item.name).apply() },
                        label={ Text(item.label) })
                }
            }
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("结合前车状态（增加推理）",Modifier.weight(1f))
                Switch(lead,{ lead=it; prefs.edit().putBoolean("lead",it).apply() },enabled=!busy)
            }
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("综合提醒声音 · 实验",Modifier.weight(1f))
                Switch(audio,{ audio=it; prefs.edit().putBoolean("fusion.audio",it).apply() },enabled=!busy)
            }
            if(audio) Row(verticalAlignment=Alignment.CenterVertically) {
                Text("离线语音（默认提示音）",Modifier.weight(1f))
                Switch(voice,{ voice=it; prefs.edit().putBoolean("voice",it).apply() },enabled=!busy)
            }
            TextButton({ options=!options }) { Text(if(options) "收起识别设置" else "加速与夜间设置") }
            if(options) {
                @Composable fun setting(key:String,title:String,initial:Boolean=false) {
                    var enabled by remember(key) { mutableStateOf(prefs.getBoolean(key,initial)) }
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text(title,Modifier.weight(1f))
                        Switch(enabled,{ enabled=it; prefs.edit().putBoolean(key,it).apply() },enabled=!busy)
                    }
                }
                setting("zoom","远灯左右交替复检",true)
                setting("night","夜间降低曝光 · 相机支持时")
                setting("gpu","GPU · 内置及外置模型")
                setting("npu","NPU · 优先尝试芯片加速")
                setting("measured","按自检耗时选择后端")
                Text("自检预热后测 3 次，选已开启的后端与 CPU 中用时较短者。未自检时优先 NPU，再尝试 GPU。部分算子可能在 CPU 执行。",fontSize=13.sp,color=muted)
            }
            if(!busy) OutlinedButton({ video.launch(arrayOf("video/*")) },Modifier.fillMaxWidth()) {
                Text("选择本地视频回放")
            }
            if(roads.enabled && !busy) {
                HorizontalDivider()
                Text("openpilot · 道路回放实验",color=mint)
                Text("视频水平视场角约 $fov° · 请使用横屏前向视频。每 50 ms 抽样，处理可能慢于原视频，无声音提醒。",fontSize=13.sp,color=muted)
                Slider(value=fov.toFloat(),onValueChange={ fov=it.toInt() },valueRange=45f..100f,
                    onValueChangeFinished={ prefs.edit().putInt("fov",fov).apply() })
                OutlinedButton({ roadVideo.launch(arrayOf("video/*")) },Modifier.fillMaxWidth(),enabled=roads.idle) {
                    Text("选择道路视频 · Supercombo")
                }
            } else if(!busy) Text("在模型管理中下载 openpilot Supercombo 可开启道路回放实验。",fontSize=13.sp,color=muted)
            Text("实验版本，仅供驻车测试。可能误认行人灯或其他车道信号，请以现场交通指示为准。",color=muted,fontSize=13.sp)
        }
        @Composable fun Status() {
            if(!landscape) Text(screen.message,fontSize=20.sp,
                color=if(screen.reading?.trafficState?.caution==true) Color(0xffffcb55) else Color.Unspecified)
            screen.roadScene?.let { scene ->
                Text("近侧车道线  左 ${(scene.left*100).toInt()}%   右 ${(scene.right*100).toInt()}%"+
                     "    前车 ${(scene.lead*100).toInt()}%",color=mint)
                Text((if(scene.calibrated) "消失点已稳定" else "使用假定视角")+
                     " · 青色为车道线，黄色为道路边界 · 仅供回放分析",fontSize=13.sp,color=muted)
            }
            val r=screen.reading
            r?.trafficState?.let { state ->
                val signal=if(state.hue==Hue.OFF) "未确认" else "候选 "+state.hue.label
                Text("本车 · "+state.ego.label+"   |   车道线 · "+(if(state.lane) "稳定" else "未确认"),
                    color=muted,fontSize=13.sp)
                Text("信号灯 · "+signal+(state.lead?.let { "   |   前车 · "+it.label } ?: ""),
                    color=if(state.caution) Color(0xffffcb55) else muted,fontSize=13.sp)
            }
            if(screen.roadScene==null) Text(if(r==null) "固定手机，确保前方灯组清晰可见" else
                "分析 ${r.ms} ms    ·    ${r.lamps.size} 个候选灯组    ·    "+
                    when(r.still) { true->"画面稳定"; false->"画面移动"; null->"状态未知" },color=muted)
            if(r!=null) Text(r.engine+"  ·  "+(if(r.lane!=null) "车道中心已稳定" else "车道未知"),color=mint,fontSize=13.sp)
            r?.lamps?.take(4)?.forEach {
                Text("${it.way.label}  ${it.hue.label}    "+(if(it.score<=0f) "未确认" else "检测 ${(it.score*100).toInt()}%")+
                    (it.seconds?.let { n->"    试读 $n 秒" } ?: ""),color=it.hue.tint())
            }
        }
        @Composable fun Header() {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("RoadLens",fontSize=if(landscape) 22.sp else 28.sp,modifier=Modifier.weight(1f))
                Text(if(active) "实时观察" else if(testing) "硬件自检" else if(busy) "视频回放" else "本地识别",color=mint)
                var menu by remember { mutableStateOf(false) }
                Box {
                    TextButton({ menu=true }) {
                        Text(when(orientation) { "landscape"->"横屏"; "portrait"->"竖屏"; else->"跟随系统" }+"  ▾")
                    }
                    DropdownMenu(menu,{ menu=false }) {
                        listOf("auto" to "跟随系统","landscape" to "横屏锁定","portrait" to "竖屏锁定").forEach { (mode,title) ->
                            DropdownMenuItem(text={Text(title)},onClick={
                                menu=false
                                orientation=mode
                                prefs.edit().putString("camera.orientation",mode).apply()
                                orient(mode)
                            })
                        }
                    }
                }
            }
        }
        if(landscape) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal=12.dp, vertical=6.dp)) {
                Header()
                Row(Modifier.weight(1f).fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1.6f).fillMaxHeight(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        Preview(screen,active,Modifier.weight(1f).fillMaxWidth())
                        Text(screen.message,fontSize=15.sp,maxLines=2,
                            color=if(screen.reading?.trafficState?.caution==true) Color(0xffffcb55) else Color.Unspecified)
                        screen.reading?.engine?.substringBefore('\n')?.let {
                            Text(it,fontSize=12.sp,color=mint,maxLines=1)
                        }
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Controls()
                        Status()
                        Settings()
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Header()
                Preview(screen,active,Modifier.fillMaxWidth().height(300.dp))
                Controls()
                Status()
                Settings()
            }
        }
    }

    private suspend fun replayRoad(uri:Uri,fov:Int)=withContext(Dispatchers.IO) {
        Monitor.view.value=Screen("正在载入 Supercombo")
        MediaMetadataRetriever().use { media ->
            media.setDataSource(this@MainActivity,uri)
            val duration=media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: error("视频时长未知")
            var count=0
            ComboSession(Supercombo.model(filesDir),fov).use { engine ->
                for(t in 0L until duration step 50L) {
                    ensureActive()
                    val frame=media.getScaledFrameAtTime(t*1000,MediaMetadataRetriever.OPTION_CLOSEST,1280,720) ?: continue
                    try {
                        require(frame.width>frame.height) { "请使用横屏前向道路视频" }
                        val start=android.os.SystemClock.elapsedRealtime()
                        val scene=engine.read(frame,t)
                        ensureActive()
                        val ms=android.os.SystemClock.elapsedRealtime()-start
                        count++
                        Monitor.view.value=Screen("道路回放 · ${t/1000}s / ${duration/1000}s · $ms ms",thumbnail(frame),roadScene=scene)
                    } finally { frame.recycle() }
                }
            }
            check(count>0) { "未能读取视频帧" }
            Monitor.view.value=Monitor.view.value.copy(message="道路回放完成 · $count 帧")
        }
    }

    private suspend fun play(uri: Uri,way:Way,lead:Boolean)=withContext(Dispatchers.IO) {
        Monitor.view.value=Screen("正在读取视频")
        MediaMetadataRetriever().use { media ->
            media.setDataSource(this@MainActivity,uri)
            val duration=media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: error("视频时长未知")
            var events=0
            Vision(this@MainActivity,way,lead).use { engine ->
                for(t in 0L until duration step 160L) {
                    ensureActive()
                    val frame=media.getFrameAtTime(t*1000,MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                    try {
                        val thumb=thumbnail(frame)
                        val r=engine.read(frame,t)
                        if(r.result.cue!=null) events++
                        Monitor.view.value=Screen("回放 ${t/1000}s · $events 次提醒候选 · "+(r.result.cue ?: r.result.status),thumb,r)
                    } finally { frame.recycle() }
                }
            }
            Monitor.view.value=Monitor.view.value.copy(message="回放完成 · $events 次提醒")
        }
    }
}

@Composable private fun Preview(s:Screen,live:Boolean,modifier:Modifier=Modifier.fillMaxWidth().height(240.dp)) {
    BoxWithConstraints(modifier.clip(RoundedCornerShape(16.dp)).background(panel),
        contentAlignment=Alignment.Center) {
        val frame=s.frame
        if(live) {
            val context=androidx.compose.ui.platform.LocalContext.current
            val view=remember(context) {
                PreviewView(context).apply {
                    implementationMode=PreviewView.ImplementationMode.COMPATIBLE
                    scaleType=PreviewView.ScaleType.FIT_CENTER
                }
            }
            DisposableEffect(view) {
                val provider=view.surfaceProvider
                Monitor.surface=provider
                onDispose { if(Monitor.surface===provider) Monitor.surface=null }
            }
            AndroidView(factory={view},modifier=Modifier.fillMaxSize())
            val fresh by produceState(false,s.captured) {
                val remaining=s.captured+500-android.os.SystemClock.elapsedRealtime()
                value=remaining>0
                if(remaining>0) delay(remaining)
                value=false
            }
            if(fresh && s.ratio>0) {
                val w=minOf(maxWidth,maxHeight*s.ratio)
                Box(Modifier.size(w,w/s.ratio)) { Overlay(s) }
            }
        } else if(frame==null) Text("等待画面",color=muted) else {
            val ratio=frame.width.toFloat()/frame.height
            val w=minOf(maxWidth,maxHeight*ratio)
            Box(Modifier.size(w,w/ratio)) {
                Image(frame.asImageBitmap(),null,Modifier.fillMaxSize())
                Overlay(s)
            }
        }
    }
}

@Composable private fun Overlay(s:Screen) {
    Canvas(Modifier.fillMaxSize()) {
        s.roadScene?.lines?.forEachIndexed { i,points ->
            for(k in 1 until points.size) {
                val p=points[k-1]; val q=points[k]
                drawLine(if(i<2) mint else Color(0xffffcb55),Offset(p.x*size.width,p.y*size.height),
                    Offset(q.x*size.width,q.y*size.height),2.dp.toPx())
            }
        }
        s.reading?.lane?.let { lane ->
            fun edge(bottom:Float,top:Float)=drawLine(mint,
                Offset(bottom*size.width,82f/90*size.height),
                Offset(top*size.width,51f/90*size.height),2.dp.toPx())
            edge(lane.lx,lane.topL)
            edge(lane.rx,lane.topR)
        }
        s.reading?.lamps?.forEach {
            val b=it.box
            drawRect(it.hue.tint(),Offset((b.x-b.w/2)*size.width,(b.y-b.h/2)*size.height),
                Size(b.w*size.width,b.h*size.height),style=Stroke(2.dp.toPx()))
        }
    }
}

@Composable private fun LensControls(lenses:List<LensOption>,key:String,live:Boolean,status:CameraStatus,
    enabled:Boolean,choose:(String)->Unit,zoom:(Float)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    val selected=lenses.firstOrNull { it.key==key }
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text("摄像头",color=muted,fontSize=13.sp)
        Box {
            OutlinedButton(onClick={ expanded=true },enabled=enabled,modifier=Modifier.fillMaxWidth()) {
                Text(selected?.label ?: "已保存的镜头 · $key",modifier=Modifier.weight(1f))
                Text("▾")
            }
            DropdownMenu(expanded,{ expanded=false }) {
                lenses.forEach { lens ->
                    DropdownMenuItem(text={
                        Column {
                            Text(lens.label)
                            if(lens.physicalId!=null) Text("物理镜头 · 依赖设备支持",color=muted,fontSize=12.sp)
                        }
                    },onClick={ expanded=false; choose(lens.key) })
                }
            }
        }
        if(live && status.ready) {
            val limits=status.range
            var slider by remember(key,status.zoom,limits) { mutableFloatStateOf(limits.clamp(status.zoom)) }
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("变焦",modifier=Modifier.weight(1f))
                Text(if(status.pending) "调整中…" else zoomLabel(slider),color=mint)
            }
            if(limits.max>limits.min) {
                Slider(value=limits.position(slider),onValueChange={slider=limits.ratio(it)},onValueChangeFinished={zoom(slider)},
                    valueRange=0f..1f,enabled=enabled)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    limits.presets().forEach { ratio ->
                        FilterChip(selected=kotlin.math.abs(status.zoom-ratio)<.04f,
                            enabled=enabled,onClick={zoom(ratio)},label={Text(zoomLabel(ratio))})
                    }
                }
                Text("范围 ${zoomLabel(limits.min)} – ${zoomLabel(limits.max)}",color=muted,fontSize=12.sp)
            } else Text("当前镜头未提供可调变焦范围",color=muted,fontSize=12.sp)
            status.boundCameraId?.let { Text("已绑定相机 ID $it",fontSize=12.sp,color=muted) }
            if(selected?.physicalId!=null) {
                Text(if(status.observedPhysical==selected.physicalId)
                    "物理 ID ${selected.physicalId} · 驱动已返回捕获结果"
                    else "已请求物理 ID ${selected.physicalId} · 等待或不支持捕获反馈",
                    fontSize=12.sp,color=muted)
                Text("固定镜头的变焦效果受厂商驱动限制",fontSize=12.sp,color=muted)
            } else status.observedPhysical?.let { Text("系统报告活动镜头 ID $it",fontSize=12.sp,color=muted) }
        } else if(!live) Text("启动相机后可实时变焦；镜头列表取决于设备开放的 Camera2 接口。",color=muted,fontSize=12.sp)
        status.notice?.takeIf { live }?.let { Text(it,color=MaterialTheme.colorScheme.error,fontSize=12.sp) }
        val context=androidx.compose.ui.platform.LocalContext.current
        TextButton(onClick={
            val report=buildString {
                append(android.os.Build.MODEL).append(" · Android ").append(android.os.Build.VERSION.RELEASE)
                append("\n可选后摄\n")
                lenses.forEach { append(it.key).append("  ").append(it.label).append('\n') }
                if(live) {
                    append("当前 ").append(status.key).append(" / 已绑定 ").append(status.boundCameraId)
                    append(" / 物理反馈 ").append(status.observedPhysical ?: "无")
                    append("\n倍率 ").append(status.zoom).append(" / ")
                        .append(status.range.min).append(" - ").append(status.range.max)
                    status.notice?.let { append('\n').append(it) }
                }
            }
            context.getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("RoadLens 镜头信息",report))
        }) { Text("复制镜头信息",fontSize=12.sp) }
    }
}
