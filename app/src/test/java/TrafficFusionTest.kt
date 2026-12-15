package io.github.tan90degrees.roadlens

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class TrafficFusionTest {
    private val lane=Lane(.16f,.84f,.36f,.64f,.5f)
    private val box=Box(.51f,.27f,.05f,.12f)
    private fun lamp(hue:Hue,b:Box=box)=Lamp(b,hue,Way.UP,.87f)
    private fun TrafficFusion.feed(t:Long,hue:Hue,ego:EgoMotion=EgoMotion.STOPPED,
        lead:LeadMotion?=null) = step(t,ego,lane,listOf(lamp(hue)),lead)

    @Test fun redThenGreenNotifiesOnce() {
        val f=TrafficFusion(Way.UP,false)
        val cues=(0L..4800L step 200L).mapNotNull { t ->
            f.feed(t,if(t<2800) Hue.RED else Hue.GREEN).result.cue
        }
        assertEquals(listOf("疑似变绿，请核对现场"),cues)
    }

    @Test fun queuedLeadMustMoveAfterLightChange() {
        val f=TrafficFusion(Way.UP,true)
        for(t in 0L..2600 step 200) assertNull(f.feed(t,Hue.RED,lead=LeadMotion.STOPPED).result.cue)
        for(t in 2800L..4000 step 200) assertNull(f.feed(t,Hue.GREEN,lead=LeadMotion.UNKNOWN).result.cue)
        assertNotNull(f.feed(4200,Hue.GREEN,lead=LeadMotion.AWAY).result.cue)
        assertNull(f.feed(4400,Hue.GREEN,lead=LeadMotion.AWAY).result.cue)
    }

    @Test fun leaderAloneCannotOverrideRed() {
        val f=TrafficFusion(Way.UP,true)
        for(t in 0L..4400 step 200) {
            assertNull(f.feed(t,Hue.RED,lead=if(t<3000) LeadMotion.STOPPED else LeadMotion.AWAY).result.cue)
        }
    }

    @Test fun cautionIsVisualOnlyAndNeedsMotionAndPersistentLamp() {
        for(ego in EgoMotion.entries) {
            val f=TrafficFusion(Way.UP,false)
            for(t in 0L..2000 step 200) {
                val s=f.feed(t,Hue.RED,ego)
                assertNull(s.result.cue)
                assertEquals(ego==EgoMotion.FORWARD && t>=1000,s.caution)
            }
        }
    }

    @Test fun lossConflictAndDiscontinuityInvalidateRedEvidence() {
        for(mode in 0..5) {
            val f=TrafficFusion(Way.UP,false)
            for(t in 0L..2400 step 200) f.feed(t,Hue.RED)
            when(mode) {
                0 -> f.step(2600,EgoMotion.STOPPED,null,listOf(lamp(Hue.GREEN)),null)
                1 -> f.step(2600,EgoMotion.STOPPED,lane,listOf(lamp(Hue.RED),lamp(Hue.GREEN)),null)
                2 -> f.feed(2600,Hue.RED,EgoMotion.UNKNOWN)
                3 -> f.feed(2600,Hue.YELLOW)
                4 -> f.step(2600,EgoMotion.STOPPED,lane,listOf(lamp(Hue.RED,box.copy(x=.63f))),null)
                5 -> Unit
            }
            val first=if(mode==5) 3200L else 2800L
            for(t in first..4400L step 200L) assertNull(f.feed(t,Hue.GREEN).result.cue)
        }
    }

    @Test fun approachAndSideCandidatesDoNotCountAsDeparture() {
        val car=Box(.5f,.78f,.24f,.22f)
        assertTrue(lane.containsVehicle(car))
        assertFalse(lane.containsVehicle(car.copy(x=.83f)))
        val variants=listOf(car.copy(w=.19f,y=.75f) to LeadMotion.AWAY,
            car.copy(w=.29f,y=.81f) to LeadMotion.APPROACH,
            car.copy(x=.43f) to LeadMotion.LEFT, car.copy(x=.57f) to LeadMotion.RIGHT)
        for((next,expected) in variants) {
            val track=LeadTracking()
            var state=LeadMotion.UNKNOWN
            for(t in 0L..1800 step 200) state=track.update(t,car)
            assertEquals(LeadMotion.STOPPED,state)
            assertEquals(LeadMotion.UNKNOWN,track.update(2000,next))
            assertEquals(LeadMotion.UNKNOWN,track.update(2200,next))
            assertEquals(expected,track.update(2400,next))
            assertEquals(LeadMotion.UNKNOWN,track.update(2600,null))
        }
    }

    @Test fun directionalEvidenceNeedsAgreementOnBothSides() {
        fun points(a:Int,b:Int,dy:Int)=(0..9).map {
            FlowPoint(if(it<5) 34 else 126,65,if(it<5) a else b,dy)
        }
        fun check(expected:EgoMotion,l:Int,r:Int,v:Int,quiet:Boolean?=false) =
            assertEquals(expected,classifyFlow(points(l,r,v),80f,36f,quiet))
        check(EgoMotion.FORWARD,-3,3,2)
        check(EgoMotion.BACKWARD,3,-3,-2)
        check(EgoMotion.LEFT,3,3,0)
        check(EgoMotion.RIGHT,-3,-3,0)
        check(EgoMotion.STOPPED,0,0,0,true)
        check(EgoMotion.UNKNOWN,0,0,0,null)
        check(EgoMotion.UNKNOWN,0,4,0)
        assertEquals(EgoMotion.UNKNOWN,classifyFlow(points(3,3,0).take(5),80f,36f,false))
    }

    @Test fun extractorRecognizesStationaryTexturedFramesAndRejectsGaps() {
        val w=LaneFit.W
        val r=Random(6)
        val pixels=IntArray(w*LaneFit.H){ r.nextInt(256)*0x010101 }
        val vp=VanishingPoint(.5f,.4f)
        val motion=VisualMotion()
        var state=EgoMotion.UNKNOWN
        for(t in 0L..1000 step 200) state=motion.observe(t,pixels,vp,true)
        assertEquals(EgoMotion.STOPPED,state)
        assertEquals(EgoMotion.UNKNOWN,motion.observe(1050,pixels,vp,false))
        assertEquals(EgoMotion.UNKNOWN,motion.observe(1800,pixels,vp,true))
        val step=VisualMotion()
        for(i in 0..5) {
            val frame=IntArray(pixels.size) { idx ->
                if(idx%w>=3*i) pixels[idx-3*i] else 0
            }
            state=step.observe(200L*i,frame,vp,false)
        }
        assertEquals(EgoMotion.LEFT,state)
    }
}
