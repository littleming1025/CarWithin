package com.example.carwithin;
import org.junit.Test;
import static org.junit.Assert.*;

public class FramePacingTest {
    @Test public void cadenceFollowsConfiguredFps() {
        assertEquals(33,FramePacing.intervalMs(30));assertEquals(50,FramePacing.intervalMs(20));
        assertEquals(100,FramePacing.intervalMs(10));assertEquals(200,FramePacing.intervalMs(5));
    }
    @Test public void decodingTimeIsSubtractedFromInterval() {
        assertEquals(23,FramePacing.delayMs(100,110,30));
        assertEquals(30,FramePacing.delayMs(100,120,20));
    }
    @Test public void slowDecodingDoesNotQueueCatchupBurst() {
        assertEquals(1,FramePacing.delayMs(100,180,30));
    }
    @Test public void captureFitsOutputWhileCropKeepsOversampling() {
        assertEquals(848,FramePacing.captureEdge(StreamProfile.defaults()));
        assertEquals(1280,FramePacing.captureEdge(new StreamProfile(848,480,30,1500000,0,StreamProfile.Scale.CROP)));
    }
    @Test(expected=IllegalArgumentException.class) public void invalidFpsRejected() {FramePacing.intervalMs(0);}
    @Test public void lateFreshFrameIsSentImmediately() {
        // Slot at 150ms, the decoder delivers the picture at 158ms: do not wait for 200ms.
        assertFalse(FramePacing.shouldSubmit(149,150,120,true,20));
        assertTrue(FramePacing.shouldSubmit(158,150,120,true,20));
    }
    @Test public void freshFramesStillRespectConfiguredMaximumRate() {
        assertFalse(FramePacing.shouldSubmit(132,133,100,true,30));
        assertTrue(FramePacing.shouldSubmit(133,133,100,true,30));
    }
    @Test public void idleSourceKeepsOriginalCadenceUnlessAdapted() {
        // Every preset except the adapted AE4i output keeps the original 2x repeat rule.
        assertFalse(FramePacing.shouldSubmit(140,130,100,false,20));
        assertTrue(FramePacing.shouldSubmit(200,130,100,false,20));
        // The adapted output fills every slot, so a still screen is not silently halved to 15 FPS.
        assertFalse(FramePacing.shouldSubmit(140,130,100,false,20,true));
        assertTrue(FramePacing.shouldSubmit(150,130,100,false,20,true));
        assertFalse(FramePacing.shouldSubmit(210,230,200,false,60,true));
        assertTrue(FramePacing.shouldSubmit(230,230,200,false,60,true));
    }
    @Test public void highFrameRatesAreSupported() {
        assertEquals(22,FramePacing.intervalMs(45));
        assertEquals(17,FramePacing.intervalMs(60));
    }
    @Test public void schedulerJitterDoesNotAccumulateIntoLostFrames() {
        long due=0;
        for(int frame=0;frame<20;frame++)due=FramePacing.nextDeadline(due+2,due,20);
        assertEquals(1000,due); // Adding the period to "now" would drift to 1040ms.
    }
    @Test public void longStallReanchorsWithoutCatchupBurst() {
        assertEquals(550,FramePacing.nextDeadline(500,100,20));
    }
    @Test public void slightlyLateFreshFrameKeepsNextRegularSlot() {
        assertEquals(200,FramePacing.nextDeadline(158,150,20));
    }
}
