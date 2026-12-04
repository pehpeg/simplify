package com.simplify.client;

/** Per-frame counters for the F3 overlay. Only touched on the client/render thread. */
public final class Stats {
    // Live counters for the frame being rendered.
    public static int entChecked, entOccluded, entDensity, entDistance, entLod1, entLod2, entLod3, entImpostorsDrawn;
    public static int teChecked, teOccluded, teDistance;
    public static int partChecked, partDistance, partDensity, partOccluded, partAdaptive, partGpu, partSpawnDropped;
    /** How often each hook fired this frame: shows which code path the modpack actually uses. */
    public static int hookShouldRender, hookRenderStatic, hookTerrain, hookRenderPass;

    // Snapshot of the last finished frame (what F3 shows).
    public static int sEntChecked, sEntOccluded, sEntDensity, sEntDistance, sEntLod1, sEntLod2, sEntLod3, sEntImpostorsDrawn;
    public static int sTeChecked, sTeOccluded, sTeDistance;
    public static int sPartChecked, sPartDistance, sPartDensity, sPartOccluded, sPartAdaptive, sPartGpu;
    public static int sHookShouldRender, sHookRenderStatic, sHookTerrain, sHookRenderPass;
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
        return sPartDistance + sPartDensity + sPartOccluded + sPartAdaptive;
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
        sEntLod3 = entLod3;
        sEntImpostorsDrawn = entImpostorsDrawn;
        sHookRenderPass = hookRenderPass;
        sTeChecked = teChecked;
        sTeOccluded = teOccluded;
        sTeDistance = teDistance;
        sPartChecked = partChecked;
        sPartDistance = partDistance;
        sPartDensity = partDensity;
        sPartOccluded = partOccluded;
        sPartAdaptive = partAdaptive;
        sHookShouldRender = hookShouldRender;
        sHookRenderStatic = hookRenderStatic;
        // terrain lists are only rebuilt when the camera moves, so keep the last non-zero count
        if (hookTerrain > 0) {
            sHookTerrain = hookTerrain;
        }
        sPartGpu = partGpu;
        spawnDroppedAccum += partSpawnDropped;
        long now = System.currentTimeMillis();
        if (now - lastSecond >= 1000) {
            sPartSpawnDroppedPerSec = spawnDroppedAccum;
            spawnDroppedAccum = 0;
            lastSecond = now;
        }
        entChecked = entOccluded = entDensity = entDistance = entLod1 = entLod2 = entLod3 = entImpostorsDrawn = 0;
        teChecked = teOccluded = teDistance = 0;
        partChecked = partDistance = partDensity = partOccluded = partAdaptive = partGpu = partSpawnDropped = 0;
        hookShouldRender = hookRenderStatic = hookTerrain = hookRenderPass = 0;
    }

    private Stats() {
    }
}
