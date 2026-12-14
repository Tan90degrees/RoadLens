package io.github.tan90degrees.roadlens

import org.junit.Assert.*
import org.junit.Test

class VisionTest {
    private val box=Box(.5f,.25f,.1f,.12f)
    private val red=Lamp(box,Hue.RED,Way.UP,.8f)
    private val green=red.copy(hue=Hue.GREEN)
    private val lane=Lane(.16f,.84f,.45f,.55f,.5f)
    private fun locked()=Decision(Way.UP).also { d ->
        for(t in 0L..3100L step 100) d.step(t,true,listOf(red))
    }
    @Test fun tileDuplicate() { assertEquals(listOf(red),mergeLights(listOf(red,red.copy(score=.6f)))) }
    @Test fun tileConflict() { assertEquals(Way.OTHER,mergeLights(listOf(red,green)).single().way) }
    @Test fun projectedLane() {
        val rgb=IntArray(160*90)
        for(y in 51..82) for(dx in -1..1) for(sign in listOf(-1,1))
            rgb[y*160+80+sign*(y-40)+dx]=0xffffff
        val fitted=LaneFit.find(rgb)!!
        assertEquals(.5f,fitted.axis,.025f)
        assertFalse(fitted.accepts(box.copy(x=.9f)))
        for(i in rgb.indices) if(i%160<80) rgb[i]=0
        assertNull(LaneFit.find(rgb))
    }
    @Test fun missingLane() {
        val d=locked()
        for(t in 3200L..5000L step 100) assertNull(d.step(t,true,listOf(green),null,true).cue)
    }
    @Test fun rejectedByGeometry() {
        val d=locked()
        for(t in 3200L..5000L step 100)
            assertNull(d.step(t,true,listOf(green),lane.copy(axis=.23f)).cue)
    }
    @Test fun noFlashCue() {
        val d=locked()
        val dark=red.copy(way=Way.OTHER,hue=Hue.OFF)
        for(t in 3200L..3500L step 100) assertNull(d.step(t,true,listOf(green)).cue)
        assertNull(d.step(3600,true,listOf(dark)).cue)
        for(t in 3700L..4200L step 100) assertNull(d.step(t,true,listOf(green)).cue)
        assertNotNull(d.step(4300,true,listOf(green)).cue)
    }
    @Test fun repeatedDarkResets() {
        val d=locked()
        for(t in 3200L..3300L step 100) d.step(t,true,listOf(red.copy(way=Way.OTHER,hue=Hue.OFF)))
        for(t in 3400L..5000L step 100) assertNull(d.step(t,true,listOf(green)).cue)
    }
    @Test fun exposure() {
        val p=Patch(10,10,IntArray(100) { if(it<65) 0xffffff else 0xff0000 })
        assertTrue(p.clipped())
    }
    @Test fun trafficShapes() {
        val n=6300
        for(k in 0..7) {
            val raw=FloatArray(12*n)
            raw[0]=320f; raw[n]=240f; raw[n*2]=30f; raw[n*3]=32f; raw[(4+k)*n]=.85f
            val lamp=Decode.traffic(raw).single()
            assertEquals(listOf(Way.ROUND,Way.LEFT,Way.UP,Way.RIGHT)[k/2],lamp.way)
            assertEquals(if(k%2==0) Hue.RED else Hue.GREEN,lamp.hue)
            assertEquals(.5f,lamp.box.x,.001f)
        }
    }
    @Test fun multiBulb() {
        val raw=FloatArray(48*4096)
        fun put(i:Int,shape:Int,color:Int) {
            for(k in 0..3) raw[k*4096+i]=.5f
            for(k in listOf(4,shape,color,14)) raw[k*4096+i]=1f
        }
        put(1200,9,5); put(1230,8,7); put(1260,11,7)
        val lamps=Decode.bulbs(raw)
        assertEquals(3,lamps.size)
        assertEquals(setOf(Way.UP,Way.ROUND,Way.OTHER),lamps.map { it.way }.toSet())
    }
}
