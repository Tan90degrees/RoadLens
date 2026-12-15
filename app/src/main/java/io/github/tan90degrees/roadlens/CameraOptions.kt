package io.github.tan90degrees.roadlens

import android.content.Context
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.exp
import java.util.Locale

internal const val AUTO_CAMERA="auto"

internal data class LensOption(val cameraId:String?,val physicalId:String?,val equivalentMm:Float?,val logical:Boolean=false) {
    val key get()=when {
        cameraId==null -> AUTO_CAMERA
        physicalId==null -> "camera:$cameraId"
        else -> "physical:$cameraId:$physicalId"
    }
    val label get()=if(cameraId==null) "自动 · 系统选择镜头" else {
        val kind=when {
            logical -> "后摄组合"
            equivalentMm==null -> "后摄"
            equivalentMm<22f -> "超广角"
            equivalentMm<40f -> "广角 / 主摄"
            else -> "长焦"
        }
        val mm=equivalentMm?.let { " · 约 ${it.toInt()}mm" } ?: ""
        val id=if(physicalId==null) "ID $cameraId" else "ID $cameraId → $physicalId"
        "$kind$mm · $id"
    }
}
internal val autoLens=LensOption(null,null,null)

// Approximate 35mm-equivalent diagonal focal length, not an optical zoom guarantee.
internal fun equivalentFocal(focal:Float,width:Float,height:Float):Float? {
    if(!focal.isFinite() || !width.isFinite() || !height.isFinite() ||
        focal<=0 || width<=0 || height<=0) return null
    return focal*hypot(36f,24f)/hypot(width,height)
}

internal fun lensCatalog(context:Context):List<LensOption> {
    val mgr=context.getSystemService(CameraManager::class.java)
    fun inspect(id:String)=runCatching { mgr.getCameraCharacteristics(id) }.getOrNull()
    fun mm(c:C?):Float? {
        val size=c?.get(C.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val focal=c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        return equivalentFocal(focal,size.width,size.height)
    }
    val options=mutableListOf(autoLens)
    val ids=runCatching { mgr.cameraIdList.toList() }.getOrDefault(emptyList())
    for(id in ids) {
        val c=inspect(id) ?: continue
        if(c.get(C.LENS_FACING)!=C.LENS_FACING_BACK) continue
        // Do not list depth-only or other auxiliary non-colour devices.
        if(c.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)!=true) continue
        options.add(LensOption(id,null,mm(c),c.physicalCameraIds.isNotEmpty()))
        for(physical in c.physicalCameraIds.sorted()) {
            if(physical==id) continue
            val child=inspect(physical)
            if(child!=null && (child.get(C.LENS_FACING)==C.LENS_FACING_FRONT ||
                child.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)==false)) continue
            options.add(LensOption(id,physical,mm(child)))
        }
    }
    return listOf(autoLens)+options.drop(1).distinctBy { it.key }
        .sortedWith(compareBy({it.equivalentMm ?: Float.MAX_VALUE},{it.key}))
}

internal data class ZoomRange(val min:Float=1f,val max:Float=1f) {
    fun clamp(value:Float):Float {
        if(!value.isFinite()) return 1f.coerceIn(min,max)
        return value.coerceIn(min,max)
    }
    fun position(ratio:Float):Float = if(max==min) 0f
        else (ln(clamp(ratio)/min)/ln(max/min)).coerceIn(0f,1f)
    fun ratio(position:Float):Float = if(!position.isFinite()) clamp(1f)
        else clamp(min*exp(ln(max/min)*position.coerceIn(0f,1f)))
    fun presets():List<Float> {
        val values=(listOf(min,1f,2f,3f,5f,10f).filter { it in min..max }).distinct().sorted()
        return (values+max).distinct()
    }
    companion object {
        fun reported(min:Float,max:Float,pinned:Boolean):ZoomRange {
            if(!min.isFinite() || !max.isFinite() || min<=0f || max<min) return ZoomRange()
            val lower=if(pinned && max>=1f) maxOf(1f,min) else min
            return ZoomRange(lower,max)
        }
    }
}

internal fun zoomLabel(value:Float)=String.format(Locale.ROOT,"%.1f×",value)

internal data class CameraLayout(val rotation:Int,val landscape:Boolean)

internal interface CameraCommands {
    fun select(key:String)
    fun zoom(value:Float)
    fun layoutChanged()
}

internal data class CameraStatus(val key:String=AUTO_CAMERA,val ready:Boolean=false,
    val range:ZoomRange=ZoomRange(),val zoom:Float=1f,val pending:Boolean=false,
    val observedPhysical:String?=null,val notice:String?=null,val boundCameraId:String?=null)

// Immutable snapshot shared by the UI thread and the single analysis worker. A change
// invalidates both in-flight frames and any result queued for UI delivery.
internal class SceneGate {
    data class State(val serial:Long,val until:Long)
    @Volatile var state=State(0,Long.MAX_VALUE)
        private set
    fun begin():Long {
        val serial=state.serial+1
        state=State(serial,Long.MAX_VALUE)
        return serial
    }
    fun finish(serial:Long,now:Long) {
        if(state.serial==serial) state=State(serial,now+400)
    }
    fun settling(now:Long):Long {
        val serial=begin()
        finish(serial,now)
        return serial
    }
    fun accepts(serial:Long,now:Long):Boolean {
        val s=state
        return s.serial==serial && now>=s.until
    }
}
