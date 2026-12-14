package io.github.tan90degrees.roadlens

import org.junit.Test
import org.junit.Assert.*

class AccelerationTest {
    @Test fun gpuForExternalWithoutNnapi() {
        assertEquals(listOf(Backend.GPU,Backend.CPU),candidates(true,false,true))
        assertEquals(listOf(Backend.NPU,Backend.GPU,Backend.NNAPI,Backend.CPU),candidates(true,true,true))
        assertEquals(listOf(Backend.NPU,Backend.GPU,Backend.CPU),candidates(true,true,false))
        assertEquals(listOf(Backend.CPU),candidates(false,false,true))
    }

    @Test fun retrySameInputAndDiscardFailedBackend() {
        val calls=mutableListOf<Backend>()
        val closed=mutableListOf<Backend>()
        val buffer=floatArrayOf(1f)
        val pipeline=Pipeline("TrafficRules",candidates(true,true,true)) { target ->
            calls.add(target)
            if(target==Backend.NPU) throw UnsatisfiedLinkError("no driver")
            object:Runner {
                override fun run(rgb:FloatArray):Array<FloatArray> {
                    assertSame(buffer,rgb)
                    if(target==Backend.GPU) error("bad shape")
                    return arrayOf(rgb)
                }
                override fun close() { closed.add(target) }
            }
        }
        repeat(2) { pipeline.run(buffer) }
        assertEquals(listOf(Backend.NPU,Backend.GPU,Backend.NNAPI),calls)
        assertEquals(listOf(Backend.GPU),closed)
        assertTrue(pipeline.report.contains("no driver"))
        assertTrue(pipeline.report.contains("bad shape"))
        pipeline.close()
        assertEquals(Backend.NNAPI,closed.last())
    }

    @Test fun neverClaimFailedGpuSucceeded() {
        val p=Pipeline("TrafficRules",listOf(Backend.GPU)) { error("driver") }
        assertThrows(IllegalStateException::class.java) { p.run(floatArrayOf()) }
        assertFalse(p.report.contains("GPU 委托"))
    }

    @Test fun trafficMultiScale() {
        val data=FloatArray(6300*72) { -12f }
        for(i in listOf(0,4800,6000)) {
            data[i*72+64+4]=8f
            for(j in 0..3) data[i*72+j*16+1]=10f
        }
        val out=Heads.traffic(data)
        assertEquals(4f,out[0],.01f)
        assertEquals(8f,out[4800],.01f)
        assertEquals(16f,out[6000],.01f)
        assertEquals(64f,out[12600+6000],.01f)
        assertTrue(out[6300*8]>.99f)
    }

    @Test fun roadRejectsBadSizeAndSuppressesOverlap() {
        assertThrows(NoSuchElementException::class.java) { Heads.road(arrayOf(FloatArray(2))) }
        val scores=FloatArray(19206*90)
        val idx=9*(40*12+18)
        scores[idx*90+9]=.9f
        scores[(idx+3)*90+9]=.75f
        val detected=Heads.road(arrayOf(FloatArray(19206*4),scores)).single()
        assertEquals(.4625f,detected.first.x,.0001f)
        assertEquals("traffic light",detected.second.first)
        assertEquals(.9f,detected.second.second,0f)
    }
}
