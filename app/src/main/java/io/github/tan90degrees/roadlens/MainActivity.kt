package io.github.tan90degrees.roadlens

import android.Manifest
import androidx.camera.view.PreviewView
import androidx.compose.ui.viewinterop.AndroidView
import android.content.Intent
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
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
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
        var voice by remember { mutableStateOf(prefs.getBoolean("voice",false)) }
        val active by Monitor.live.collectAsState()
        val screen by Monitor.view.collectAsState()
        val scope=rememberCoroutineScope()
        var replay by remember { mutableStateOf<Job?>(null) }
        val manager=(application as RoadLensApp).models
        val model by manager.state.collectAsState()
        var managing by rememberSaveable { mutableStateOf(false) }
        var options by remember { mutableStateOf(false) }
        var testing by remember { mutableStateOf(false) }
        var diagnostics by rememberSaveable { mutableStateOf("") }
        val busy=active || replay!=null || testing
        val service=Intent(this,LensService::class.java)
        fun begin() {
            startForegroundService(service.putExtra("way",way.name).putExtra("lead",lead).putExtra("voice",voice))
        }
        val grant=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if(it) begin() else Monitor.view.value=Screen("需要相机权限，仍可回放视频")
        }
        val video=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if(uri!=null && !busy) replay=scope.launch {
                try { play(uri,way,lead) }
                catch(e:CancellationException) { Monitor.view.value=Screen("回放已停止"); throw e }
                catch(e:Exception) { Monitor.view.value=Screen("回放失败 · "+e.message) }
                finally { replay=null }
            }
        }
        if(managing) {
            ModelCenter(manager,model,busy) { managing=false }
            return
        }
        Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement=Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("RoadLens",fontSize=28.sp,modifier=Modifier.weight(1f))
                Text(if(active) "●  实时观察" else if(testing) "硬件自检" else if(busy) "●  视频回放" else "本地识别",color=mint)
            }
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
            Text("灯组定位 → 原图裁剪 → 灯泡复核",color=muted,fontSize=13.sp)
            Preview(screen,active)
            Text(screen.message,fontSize=20.sp)
            val r=screen.reading
            Text(if(r==null) "固定手机，确保前方灯组清晰可见" else
                "分析 ${r.ms} ms    ·    ${r.lamps.size} 个候选灯组    ·    "+
                    when(r.still) { true->"画面稳定"; false->"画面移动"; null->"状态未知" },color=muted)
            if(r!=null) Text(r.engine+"  ·  "+(if(r.lane!=null) "双侧车道线" else "车道未知"),color=mint,fontSize=13.sp)
            r?.lamps?.take(4)?.forEach {
                Text("${it.way.label}  ${it.hue.label}    "+(if(it.score<=0f) "未确认" else "检测 ${(it.score*100).toInt()}%")+
                    (it.seconds?.let { n->"    试读 $n 秒" } ?: ""),color=it.hue.tint())
            }
            HorizontalDivider()
            Text("关注灯型",color=muted)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Way.entries.dropLast(1).forEach { item ->
                    FilterChip(selected=item==way, enabled=!busy,
                        onClick={ way=item; prefs.edit().putString("way",item.name).apply() },
                        label={ Text(item.label) })
                }
            }
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("前车移动提醒 · 实验",Modifier.weight(1f))
                Switch(lead,{ lead=it; prefs.edit().putBoolean("lead",it).apply() },enabled=!busy)
            }
            Row(verticalAlignment=Alignment.CenterVertically) {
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
                setting("strict","无可靠车道线时静默")
                setting("night","夜间降低曝光 · 相机支持时")
                setting("gpu","GPU · 内置及外置模型")
                setting("npu","NPU · 优先尝试芯片加速")
                setting("measured","按自检耗时选择后端")
                Text("自检预热后测 3 次，选已开启的后端与 CPU 中用时较短者。未自检时优先 NPU，再尝试 GPU。部分算子可能在 CPU 执行。",fontSize=13.sp,color=muted)
            }
            Button(enabled=!testing,onClick={
                when {
                    active -> stopService(service)
                    replay!=null -> replay?.cancel()
                    checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED -> begin()
                    else -> grant.launch(Manifest.permission.CAMERA)
                }
            },modifier=Modifier.fillMaxWidth().height(54.dp)) { Text(if(testing) "自检中" else if(busy) "停止" else "启动相机") }
            if(!busy) OutlinedButton({ video.launch(arrayOf("video/*")) },Modifier.fillMaxWidth()) {
                Text("选择本地视频回放")
            }
            Text("实验版本，仅供驻车测试。可能误认行人灯或其他车道信号，请以现场交通指示为准。",color=muted,fontSize=13.sp)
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
                        Monitor.view.value=Screen("回放 ${t/1000}s · $events 次 · "+(r.result.cue ?: r.result.status),thumb,r)
                    } finally { frame.recycle() }
                }
            }
            Monitor.view.value=Monitor.view.value.copy(message="回放完成 · $events 次提醒")
        }
    }
}

@Composable private fun Preview(s:Screen,live:Boolean) {
    Box(Modifier.fillMaxWidth().height(240.dp).clip(RoundedCornerShape(22.dp)).background(panel),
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
                Monitor.surface=view.surfaceProvider
                onDispose { if(Monitor.surface===view.surfaceProvider) Monitor.surface=null }
            }
            AndroidView(factory={view},modifier=Modifier.fillMaxSize())
            val fresh by produceState(false,s.captured) {
                val remaining=s.captured+500-android.os.SystemClock.elapsedRealtime()
                value=remaining>0
                if(remaining>0) delay(remaining)
                value=false
            }
            if(fresh && s.ratio>0) Box(Modifier.aspectRatio(s.ratio)) { Overlay(s) }
        } else if(frame==null) Text("等待画面",color=muted) else {
            Box(Modifier.aspectRatio(frame.width.toFloat()/frame.height)) {
                Image(frame.asImageBitmap(),null,Modifier.fillMaxSize())
                Overlay(s)
            }
        }
    }
}

@Composable private fun Overlay(s:Screen) {
    Canvas(Modifier.fillMaxSize()) {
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
