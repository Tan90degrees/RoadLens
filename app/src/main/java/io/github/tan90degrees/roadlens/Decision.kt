package io.github.tan90degrees.roadlens

import kotlin.math.*

enum class Way(val label: String) { LEFT("左转"), UP("直行"), RIGHT("右转"), ROUND("圆灯"), OTHER("不明") }
enum class Hue(val label: String) { RED("红"), YELLOW("黄"), GREEN("绿"), OFF("未知") }

data class Box(val x: Float, val y: Float, val w: Float, val h: Float) {
    fun matches(b: Box) = abs(x-b.x) < .45f * min(w,b.w) &&
        abs(y-b.y) < .45f * min(h,b.h) && b.w/w in .6f..1.65f && b.h/h in .6f..1.65f
}
data class Lamp(val box: Box, val hue: Hue, val way: Way, val score: Float, val seconds: Int? = null)
data class Result(val status: String, val cue: String? = null)

class Decision(private val way: Way) {
    private var last = -1L
    private var stop = -1L
    private var red = -1L
    private var green = -1L
    private var locked = false
    private var anchor: Box? = null
    private var done = false
    private var moving = -1L
    private var samples = 0
    private var dark = -1L

    private fun clear() {
        red = -1; green = -1; anchor = null; locked = false; samples = 0; dark = -1
    }

    // null means insufficient visual texture or discontinuous video.
    fun step(t: Long, still: Boolean?, lamps: List<Lamp>, lane: Lane? = null, strict: Boolean = false): Result {
        if (last >= 0 && t-last !in 1..500) {
            clear(); stop = -1; moving = -1
        }
        last = t
        if (still != true) {
            clear(); stop = -1
            if (still == false) {
                if (moving < 0) moving = t
                if (t-moving >= 1500) done = false
            } else moving = -1
            return Result(if (still == null) "运动状态不明" else "画面移动中")
        }
        moving = -1
        if (done) return Result("本轮已提醒")
        if (stop < 0) stop = t
        if (t-stop < 2000) return Result("确认静止中")
        if (strict && lane == null) { clear(); return Result("未确认车道线") }
        val lamp = lamps.filter { it.way == way }.singleOrNull()
        // Tolerate a single dark exposure of a still-detected housing only.
        val only=lamps.singleOrNull()
        if (only!=null && only.way==Way.OTHER && only.hue==Hue.OFF && only.score>=.6f &&
            locked && anchor?.matches(only.box)==true && dark<0 && (lane==null || lane.accepts(only.box))) {
            dark=t; green=-1; samples=0
            return Result("疑似频闪，暂停确认")
        }
        if (dark>=0 && t-dark>220) clear()
        dark=-1
        if (lamp == null || lamp.score < .45f || (lane!=null && !lane.accepts(lamp.box)) || lamps.any { it.way == Way.OTHER } ||
            (way == Way.ROUND && lamps.size != 1) ||
            (anchor?.matches(lamp.box) == false)) {
            clear()
            return Result("未找到唯一目标")
        }
        when (lamp.hue) {
            Hue.RED -> {
                if (green >= 0) clear()
                if (red < 0) { red = t; anchor = lamp.box }
                if (t-red >= 1000) locked = true
            }
            Hue.GREEN -> if (locked) {
                if (green < 0) green = t
                if (++samples >= 3 && t-green >= 600) {
                    done = true
                    clear()
                    return Result("灯色发生变化", "检测到绿灯，请观察路口")
                }
                return Result("确认变灯中")
            }
            else -> clear()
        }
        return Result(if (locked) "已锁定红灯" else "观察信号灯")
    }
}

// Track a centered vehicle by its lower edge and apparent width.
class Lead {
    private var base: Box? = null
    private var since = -1L
    private var count = 0
    private var sent = false
    private var last = -1L
    fun left(t: Long, still: Boolean?, car: Box?): Boolean {
        if (still != true || car == null || t-last !in 1..500) {
            base = null; count = 0
            if (still == false) sent = false
            last = t
            return false
        }
        last = t
        val b = base
        if (b == null || !b.matches(car) || car.w > b.w*1.12f) {
            base = car; since = t; count = 0
        } else if (t-since >= 2000 && car.w < b.w*.85f && car.y+car.h/2 < b.y+b.h*.41f) {
            if (++count >= 3 && !sent) { sent = true; return true }
        } else count = 0
        return false
    }
}
