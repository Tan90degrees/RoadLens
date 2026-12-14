package io.github.tan90degrees.roadlens

import org.junit.Test
import org.junit.Assert.*
import kotlin.math.abs

class ReplayTest {
    private val box=Box(.5f,.3f,.1f,.15f)
    private val red=Lamp(box,Hue.RED,Way.UP,.88f)
    private val green=red.copy(hue=Hue.GREEN)
    private fun run(frames:(Long)->List<Lamp>) = Decision(Way.UP).let { d ->
        (0L..6000L step 100).filter { d.step(it,true,frames(it)).cue!=null }
    }
    @Test fun singleConfirmedEvent() {
        assertEquals(listOf(3800L),run { listOf(if(it<3200) red else green) })
    }
    @Test fun initialGreen() { assertTrue(run { listOf(green) }.isEmpty()) }
    @Test fun otherLane() { assertTrue(run { listOf(red,green.copy(way=Way.LEFT)) }.isEmpty()) }
    @Test fun duplicates() { assertTrue(run { if(it<3200) listOf(red) else listOf(red,green) }.isEmpty()) }
    @Test fun uncertain() { assertTrue(run { if(it<3200) listOf(red) else listOf(green,red.copy(way=Way.OTHER)) }.isEmpty()) }
    @Test fun shortFlash() { assertTrue(run { listOf(if(it in 3200L..3600L) green else red) }.isEmpty()) }
    @Test fun jump() { assertTrue(run { listOf(if(it<3200) red else green.copy(box=box.copy(x=.75f))) }.isEmpty()) }
    @Test fun lost() { assertTrue(run { if(it==3200L) emptyList() else listOf(if(it<3200) red else green) }.isEmpty()) }
    @Test fun gap() {
        val d=Decision(Way.UP)
        for(t in 0L..3100L step 100) d.step(t,true,listOf(red))
        for(t in 4000L..6000L step 100) assertNull(d.step(t,true,listOf(green)).cue)
    }
    @Test fun resetAfterMotion() {
        val d=Decision(Way.UP)
        val events=(0L..12000L step 100).filter {
            d.step(it,it !in 5000L..6900L,listOf(if(it<3200 || it in 7000L..10100L) red else green)).cue!=null
        }
        assertEquals(listOf(3800L,10800L),events)
    }
    @Test fun circles() {
        val circle=IntArray(441) { if((it%21-10)*(it%21-10)+(it/21-10)*(it/21-10)<=100) 0xff1111 else 0 }
        assertEquals(Hue.RED to Way.ROUND,Patch(21,21,circle).signal())
        assertEquals(Hue.YELLOW,color(0xffbf00))
        assertEquals(Hue.OFF,color(0xffffff))
    }
    @Test fun arrows() {
        for(dir in listOf(Way.LEFT,Way.UP,Way.RIGHT)) {
            val px=IntArray(625) {
                val x=it%25; val y=it/25
                val a=when(dir) { Way.LEFT->x; Way.UP->y; else->24-x }
                val d=abs((if(dir==Way.UP) x else y)-12)
                if(d<=2 || (a<=12 && d in a-4..a)) 0x00ff33 else 0
            }
            assertEquals(Hue.GREEN to dir,Patch(25,25,px).signal())
        }
    }
    @Test fun timer() {
        val pixels=IntArray(12*24) {
            val x=it%12; val y=it/12
            if(x<2 || x>=10 || y<2 || y>=22 || y in 11..12) 0xff0000 else 0
        }
        assertEquals(8,Patch(12,24,pixels).countdown(Hue.RED))
    }
    @Test fun lowTexture() { assertNull(Motion().estimate(0,IntArray(320))) }
    @Test fun leadMovement() {
        val l=Lead()
        val events=(0L..4000L step 100).filter {
            l.left(it,true,if(it<2500) box else box.copy(w=.08f,y=.26f))
        }
        assertEquals(listOf(2700L),events)
    }
}
