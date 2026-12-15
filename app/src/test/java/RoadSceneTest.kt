package io.github.tan90degrees.roadlens

import org.junit.Assert.*
import org.junit.Test

class RoadSceneTest {
    private val lane=Lane(.1f,.9f,.44f,.56f,.5f)

    @Test fun consecutivePairsOnly() {
        val cal=RoadCalibration()
        repeat(4) { assertNull(cal.observe(it*80L,lane)) }
        assertEquals(lane,cal.observe(320,lane))
        assertTrue(cal.stable!!.horizon in .46f.. .53f)
        assertNull(cal.observe(400,null))
        assertNull(cal.stable)
        repeat(5) { cal.observe(500+it*80L,lane) }
        assertNotNull(cal.stable)
        assertNull(cal.observe(900,lane.copy(axis=.68f)))
        assertNull(cal.stable)
    }

    @Test fun gapsAndRewinds() {
        val cal=RoadCalibration()
        repeat(5) { cal.observe(it*100L,lane) }
        assertNull(cal.observe(999,lane))
        repeat(5) { cal.observe(1100+it*100L,lane) }
        assertNull(cal.observe(0,lane))
        assertNull(cal.observe(1,lane.copy(topL=.1f,topR=.9f)))
    }

    @Test fun temporalAndYuvLayout() {
        val frames=ShortArray(ComboLayout.FRAME*2)
        val rgb=IntArray(512*256)
        val lut=ShortArray(256) { it.toShort() }
        rgb[0]=0xff0000; rgb[1]=0x00ff00; rgb[512]=0x0000ff; rgb[513]=0xffffff
        ComboLayout.pack(rgb,frames,lut,true)
        val expected=listOf(82,41,144,235,128,128)
        for(i in 0..5) {
            assertEquals(expected[i],frames[i*32768].toInt())
            assertEquals(expected[i],frames[ComboLayout.FRAME+i*32768].toInt())
        }
        rgb.fill(0)
        ComboLayout.pack(rgb,frames,lut,false)
        assertEquals(82,frames[0].toInt())
        assertEquals(16,frames[ComboLayout.FRAME].toInt())
    }

    @Test fun correctHistoryWithoutPadding() {
        val history=ShortArray(99*128) { it.toShort() }
        val output=ShortArray(6120) { it.toShort() }
        ComboLayout.advance(history,output)
        assertEquals(128,history[0].toInt())
        assertEquals(5990,history[history.size-128].toInt())
        assertEquals(6117,history.last().toInt())
    }

    @Test fun decodeNearLanesAndLeadMixture() {
        val raw=FloatArray(6120)
        raw[5486]=3f; raw[5488]=-3f
        raw[5857]=2f
        raw[5755]=10f; raw[5755+51]=20f
        raw[5755+99]=1f
        val scene=decodeRoad(raw,null,16/9f,.6f)
        assertTrue(scene.left>.9f && scene.right<.1f)
        assertTrue(scene.lines.first().isNotEmpty())
        assertTrue(scene.lines[1].isEmpty())
        assertEquals(20f,scene.leadX!!,.001f)
        assertFalse(scene.calibrated)
        raw[5857]=-2f
        assertNull(decodeRoad(raw,null,1f,1f).leadX)
        raw[0]=Float.NaN
        assertThrows(IllegalArgumentException::class.java) { decodeRoad(raw,null,1f,1f) }
    }
}
