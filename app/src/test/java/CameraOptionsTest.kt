package io.github.tan90degrees.roadlens

import org.junit.Assert.*
import org.junit.Test

class CameraOptionsTest {
    @Test fun idDistinguishesPhysicalStreamsAndLogicalCameras() {
        assertEquals("auto",autoLens.key)
        assertEquals("camera:0",LensOption("0",null,26f,true).key)
        assertEquals("physical:0:2",LensOption("0","2",75f).key)
        assertTrue(LensOption("0",null,26f,true).label.contains("后摄组合"))
        assertTrue(LensOption("0","2",75f).label.contains("长焦"))
        assertTrue(LensOption("1",null,15f).label.contains("超广角"))
        assertTrue(LensOption("3",null,26f).label.contains("主摄"))
    }
    @Test fun estimateFocalFromSensorSize() {
        assertEquals(43.2666f,equivalentFocal(5f,4f,3f)!!,.001f)
        assertNull(equivalentFocal(0f,4f,3f))
        assertNull(equivalentFocal(5f,Float.NaN,3f))
    }
    @Test fun deviceRangesAndLogarithmicSlider() {
        val auto=ZoomRange.reported(.6f,100f,false)
        val pinned=ZoomRange.reported(.6f,100f,true)
        assertEquals(.6f,auto.clamp(.1f),.001f)
        assertEquals(1f,pinned.clamp(.1f),.001f)
        assertEquals(100f,auto.clamp(101f),.001f)
        for(r in listOf(.6f,1f,2f,3f,5f,10f,100f)) {
            assertEquals(r,auto.ratio(auto.position(r)),.001f)
        }
        assertTrue(auto.presets().contains(1f))
        assertTrue(auto.presets().contains(100f))
        assertEquals(ZoomRange(),ZoomRange.reported(0f,2f,false))
        assertEquals(1f,ZoomRange().ratio(.5f),0f)
    }
    @Test fun oldResultsAndPendingZoomCannotCrossChanges() {
        val gate=SceneGate()
        assertFalse(gate.accepts(0,1000))
        val first=gate.begin()
        assertFalse(gate.accepts(first,1000))
        gate.finish(first,1000)
        assertFalse(gate.accepts(first,1399))
        assertTrue(gate.accepts(first,1400))
        val second=gate.begin()
        gate.finish(first,1450)
        assertFalse(gate.accepts(first,2000))
        assertFalse(gate.accepts(second,2000))
        gate.finish(second,2100)
        assertTrue(gate.accepts(second,2500))
        val third=gate.settling(2600)
        assertFalse(gate.accepts(second,3100))
        assertTrue(gate.accepts(third,3100))
    }
}
