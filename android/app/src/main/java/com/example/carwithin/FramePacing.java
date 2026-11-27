package com.example.carwithin;

/** Shared cadence subtracts processing time, without queueing catch-up work. */
public final class FramePacing {
    private FramePacing() {}
    public static long intervalMs(int fps) {
        if(fps<5 || fps>60)throw new IllegalArgumentException("FPS须为5–60");
        return Math.round(1000.0/fps);
    }
    public static long delayMs(long start,long end,int fps) {
        return Math.max(1,intervalMs(fps)-Math.max(0,end-start));
    }
    /** Original cadence: a still picture is repeated once per two intervals. */
    public static boolean shouldSubmit(long now,long nextDue,long lastSubmitted,boolean fresh,int fps) {
        return shouldSubmit(now,nextDue,lastSubmitted,fresh,fps,false);
    }
    /**
     * [keepCadence] keeps the output rate when no fresh frame exists, instead of the original 2×
     * repeat rule (which silently halved a 30 FPS stream to 15 FPS on a static screen). Only the
     * adapted instrument output opts in; every other preset keeps the original behaviour.
     */
    public static boolean shouldSubmit(long now,long nextDue,long lastSubmitted,boolean fresh,int fps,boolean keepCadence) {
        long repeatAfter=keepCadence?intervalMs(fps):Math.max(100,intervalMs(fps)*2);
        return now>=nextDue && (fresh || lastSubmitted<0 || now-lastSubmitted>=repeatAfter);
    }
    /** Small scheduler jitter keeps the cadence grid; a long stall starts a new grid. */
    public static long nextDeadline(long now,long due,int fps) {
        long interval=intervalMs(fps);
        return now-due>interval/2?now+interval:due+interval;
    }
    public static int captureEdge(StreamProfile profile) {
        return profile.scale()==StreamProfile.Scale.CROP?1280:Math.min(1280,Math.max(640,Math.max(profile.width(),profile.height())));
    }
}
