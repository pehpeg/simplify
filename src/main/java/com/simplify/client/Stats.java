package com.simplify.client;

/** Per-frame counters for the F3 overlay. Only touched on the client/render thread. */
public final class Stats {
    // Live counters for the frame being rendered.
    public static int entChecked, entOccluded, entDensity, entDistance, entLod1, entLod2;
    public static int teChecked, teOccluded, teDistance;
    public static int partChecked, partDistance, partDensity, partGpu, partSpawnDropped;

    // Snapshot of the last finished frame (what F3 shows).
    public static int sEntChecked, sEntOccluded, sEntDensity, sEntDistance, sEntLod1, sEntLod2;
    public static int sTeChecked, sTeOccluded, sTeDistance;
    public static int sPartChecked, sPartDistance, sPartDensity, sPartGpu;
    public static int sPartSpawnDroppedPerSec;
    public static int sPartLive;

    private static int spawnDroppedAccum;
    private static long lastSecond;

    public static int entCulled() {
        return sEntOccluded + sEntDensity + sEntDistance;
    }

    public static int teCulled() {
        return sTeOccluded + sTeDistance;
    }

    public static int partCulled() {
        return sPartDistance + sPartDensity;
    }

    public static void setLiveParticles(int n) {
        sPartLive = n;
    }

    public static void endFrame() {
        sEntChecked = entChecked;
        sEntOccluded = entOccluded;
        sEntDensity = entDensity;
        sEntDistance = entDistance;
        sEntLod1 = entLod1;
        sEntLod2 = entLod2;
        sTeChecked = teChecked;
        sTeOccluded = teOccluded;
        sTeDistance = teDistance;
        sPartChecked = partChecked;
        sPartDistance = partDistance;
        sPartDensity = partDensity;
        sPartGpu = partGpu;
        spawnDroppedAccum += partSpawnDropped;
        long now = System.currentTimeMillis();
        if (now - lastSecond >= 1000) {
            sPartSpawnDroppedPerSec = spawnDroppedAccum;
            spawnDroppedAccum = 0;
            lastSecond = now;
        }
        entChecked = entOccluded = entDensity = entDistance = entLod1 = entLod2 = 0;
        teChecked = teOccluded = teDistance = 0;
        partChecked = partDistance = partDensity = partGpu = partSpawnDropped = 0;
    }

    private Stats() {
    }
}
