package io.github.tan90degrees.roadlens

import org.junit.Assert.*
import org.junit.Test

class StageTest {
    private val box=Box(.6f,.3f,.1f,.12f)
    private val d=Lamp(box,Hue.RED,Way.LEFT,.91f)
    private val target=Target(123,d,box.context(1920,1080),true)

    @Test fun squareAndPadding() {
        val win=Window.fit(fullImage,1920,1080,256,256)
        assertEquals(.5625f,win.content.h,.00001f)
        assertNull(win.unproject(Box(.3f,.1f,.04f,.03f)))
        val b=win.unproject(Box(.3f,.5f,.04f,.05625f))!!
        assertEquals(.1f,b.h,.00001f)
        val roi=box.context(1920,1080)
        assertEquals(roi.w*1920,roi.h*1080,.01f)
        assertFalse(box.containsCenter(box.copy(x=.7f)))
        assertTrue(box.copy(x=.01f).context(1920,1080).let { it.x-it.w/2>=0f })
    }
    @Test fun reuseOnlyGeometry() {
        val s=SearchPlan()
        assertNull(s.reuse(0,true))
        s.scanned(0,listOf(d))
        val cached=s.reuse(100,true)!!.single()
        assertEquals(Hue.OFF,cached.hue)
        assertEquals(Way.OTHER,cached.way)
        assertNull(s.reuse(261,true))
        s.scanned(261,listOf(d))
        assertNull(s.reuse(300,false))
        assertNull(s.reuse(320,true))
    }
    @Test fun alternateZoom() {
        val s=SearchPlan()
        assertTrue(s.zoom(0)!!.x<.5f)
        assertNull(s.zoom(110))
        assertTrue(s.zoom(300)!!.x>.5f)
    }
    @Test fun alternateExpertAndVeto() {
        val expert=Specialist<String> { frame,t -> assertEquals("original",frame); listOf(t.detection) }
        val alternative=SecondStage(expert)
        assertEquals(d,alternative.read("original",target).single())
        val review=Review(123,box,Way.LEFT,Hue.GREEN)
        assertEquals(0f,confirmed(d,target,review).score,0f)
        assertEquals(d,confirmed(d,target,review.copy(time=122)))
        assertEquals(d,confirmed(d,target,review.copy(box=box.copy(x=.8f))))
        assertEquals(Way.OTHER,confirmed(d.copy(way=Way.UP),target,null).way)
        assertTrue(SecondStage(Specialist<String>{_,_->emptyList()}).read("original",target).isEmpty())
    }
    @Test fun rankOnlyEnabled() {
        val times=mapOf(Backend.CPU to 10L,Backend.GPU to 2L,Backend.NPU to 1L)
        assertEquals(listOf(Backend.GPU,Backend.CPU),ranked(candidates(true,false,true),times))
        assertEquals(listOf(Backend.CPU),ranked(candidates(false,false,true),times))
        assertEquals(Backend.CPU,ranked(candidates(true,false,true),times+(Backend.GPU to 99L)).first())
    }
    @Test fun shiftAndLoss() {
        val tracker=RegionTracker()
        val a=IntArray(160*90) { ((it*13+it/160*19)%120) shl 8 }
        tracker.remember(a)
        val moved=IntArray(a.size) { a[maxOf(0,it-1)] }
        assertEquals(box.x+1/160f,tracker.update(box,moved)!!.x,.00001f)
        assertNull(tracker.update(box,IntArray(a.size){0xffffff}))
    }

    @Test fun delayedReviewIsBoundedAndCanOnlyVeto() {
        var answer:Review?=null
        val provider=object:SceneReviewer<String> {
            override fun offer(frame:String,target:Target,primary:List<Lamp>) {}
            override fun latest()=answer
            override fun close() {}
        }
        val weak=d.copy(score=.6f)
        val stage=SecondStage(Specialist<String> { _,_ -> listOf(weak) },provider)
        assertEquals(weak,stage.read("a",target).single())
        answer=Review(target.time,box,Way.LEFT,Hue.GREEN)
        assertEquals(Way.OTHER,stage.read("b",target.copy(time=250)).single().way)
        assertEquals(weak,stage.read("c",target.copy(time=320)).single())
        answer=Review(320,box,Way.LEFT,Hue.GREEN)
        assertEquals(weak,stage.read("d",target.copy(time=780)).single())
        stage.close()
    }
    @Test fun meterReportsProcessingAndThroughputSeparately() {
        val meter=AnalysisMeter()
        repeat(4) { meter.record(1000L+100*it,1050L+100*it) }
        val result=meter.record(1400L,1450L)
        assertTrue(result.contains("10.0 FPS"))
        assertTrue(result.contains("50 ms"))
    }
}
