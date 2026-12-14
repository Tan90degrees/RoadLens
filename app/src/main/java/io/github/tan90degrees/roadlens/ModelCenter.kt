package io.github.tan90degrees.roadlens

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

class RoadLensApp : Application() {
    internal val roads by lazy {
        val prefs=getSharedPreferences("lens",MODE_PRIVATE)
        ModelManager(ModelFiles(filesDir,Supercombo.SIZE,Supercombo.SHA,Supercombo.NAME),
            { prefs.getBoolean("combo",false) }, { prefs.edit().putBoolean("combo",it).apply() },
            { GithubSource(Supercombo.SOURCE) })
    }
    internal val models by lazy {
        val prefs = getSharedPreferences("lens", MODE_PRIVATE)
        ModelManager(ModelFiles(filesDir), { prefs.getBoolean("custom", false) },
            { prefs.edit().putBoolean("custom", it).apply() })
    }
}

private fun storage(bytes: Long) = String.format(Locale.ROOT, "%.2f MiB", bytes / 1048576.0)
private val hint = Color(0xFFABC0CD)
private val card = Color(0xFF15232E)

@Composable
internal fun ModelCenter(manager: ModelManager, state: ModelState, active: Boolean, back: () -> Unit) {
    BackHandler(onBack = back)
    val app=LocalContext.current.applicationContext as RoadLensApp
    val roads by app.roads.state.collectAsState()
    val accent = MaterialTheme.colorScheme.primary
    Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back) { Text("‹ 返回") }
            Spacer(Modifier.weight(1f))
            Text("RoadLens", color = hint, fontSize = 14.sp)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("模型管理", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text(if (active) "请先停止相机或回放，再切换或删除模型。"
                else "下次识别将使用 " + if (state.enabled) "TrafficRules" else "内置模型", color = hint)
            DownloadCard(manager,state,active,false)
            DownloadCard(app.roads,roads,active,true)
            Column(Modifier.fillMaxWidth().background(card, RoundedCornerShape(20.dp)).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("EfficientDet + Autoware", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(if (state.enabled) "Autoware 复核已启用" else "内置 · 已启用", color = accent)
                Text("随应用提供，支持离线识别，不能单独删除。", color = hint, fontSize = 14.sp)
            }
            Text("下载可能使用移动数据。暂停保留进度，取消清除临时文件。下载或导入成功后，下次识别自动使用新模型。识别在手机本地完成。", color = hint, fontSize = 13.sp)
        }
    }
}

@Composable private fun DownloadCard(manager:ModelManager,state:ModelState,active:Boolean,combo:Boolean) {
    val name=if(combo) "openpilot Supercombo" else "TrafficRules"
    val size=if(combo) Supercombo.SIZE else TrafficRules.SIZE
    val accent=MaterialTheme.colorScheme.primary
    var deleting by rememberSaveable { mutableStateOf(false) }
    val resolver = LocalContext.current.applicationContext.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !active) manager.install { requireNotNull(resolver.openInputStream(uri)) }
    }
    val ratio = (state.bytes.toFloat()/size).coerceIn(0f,1f)
    Column(Modifier.fillMaxWidth().background(card, RoundedCornerShape(20.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(name, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Text((if(combo) "v0.9.4   ·   FP16   ·   " else "v2.0.0   ·   FP32   ·   ") + storage(size), color = accent)
        Text(if(combo) "仅用于独立道路视频回放。估算车道线、道路边界和前车存在概率，不触发提醒。" else "识别圆灯和左转、直行、右转箭头。没有独立黄灯类别。", fontSize = 14.sp)
        Text(if(combo) "来源  commaai / openpilot · supercombo.onnx" else "来源  GitHub / LIU42 / TrafficRules", color = hint, fontSize = 13.sp)
        HorizontalDivider()
        val title = when (state.phase) {
            Phase.FETCHING -> if (state.bytes == 0L) "正在连接" else "正在下载"
            Phase.PAUSING -> "正在暂停"
            Phase.CANCELLING -> "正在取消"
            Phase.CHECKING -> "正在校验 SHA-256"
            Phase.IMPORTING -> "正在导入并校验"
            Phase.DELETING -> "正在清理"
            Phase.IDLE -> when {
                state.enabled -> "已启用"
                state.installed -> "已安装"
                state.error != null -> "操作失败"
                state.bytes > 0 -> "已暂停"
                else -> "未安装"
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            if (!state.installed && (state.bytes > 0 || state.phase == Phase.FETCHING))
                Text("${(ratio * 100).toInt()}%", color = accent)
        }
        if (!state.idle || state.bytes > 0) {
            if (state.phase in listOf(Phase.CHECKING, Phase.IMPORTING, Phase.DELETING))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            else {
                LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
                Text(storage(state.bytes) + " / " + storage(size), color = hint, fontSize = 13.sp)
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        when {
            state.phase == Phase.FETCHING -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ manager.stop(false) }, Modifier.weight(1f)) { Text("暂停") }
                OutlinedButton({ manager.stop(true) }, Modifier.weight(1f)) { Text("取消下载") }
            }
            state.idle && state.installed -> {
                Button({ manager.enable(!state.enabled) }, Modifier.fillMaxWidth(), enabled = !active) {
                    Text(if(combo) (if(state.enabled) "关闭道路回放入口" else "启用道路回放") else if (state.enabled) "切换到内置模型" else "启用 TrafficRules")
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ picker.launch(arrayOf("*/*")) }, enabled = !active) { Text("重新导入") }
                    TextButton({ deleting = true }, enabled = !active) {
                        Text("删除模型", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            state.idle -> {
                Button({ manager.download() }, Modifier.fillMaxWidth(), enabled = !active) {
                    Text(when {
                        state.bytes > 0 -> "继续下载"
                        state.error != null -> "重新下载"
                        else -> "下载并启用"
                    })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ picker.launch(arrayOf("*/*")) }, enabled = !active) { Text("本地导入") }
                    if (state.hasTask) TextButton({ manager.stop(true) }) { Text("取消下载") }
                }
            }
        }
    }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false },
        title = { Text("删除 $name？") },
        text = { Text("释放 " + storage(size) + if(combo) "，关闭道路回放入口。" else "，并恢复使用内置模型。") },
        confirmButton = {
            TextButton({ deleting = false; manager.delete() }, enabled = state.idle && !active) { Text("删除") }
        },
        dismissButton = { TextButton({ deleting = false }) { Text("保留") } })
}
