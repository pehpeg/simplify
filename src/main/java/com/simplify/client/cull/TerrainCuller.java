package com.simplify.client.cull;

import com.simplify.SimplifyConfig;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/**
 * Cave/terrain culling layered on Relictium.
 * <p>
 * Relictium's visibility graph decides which 16^3 sections can be seen through open faces, then calls
 * {@code addChunkToRenderLists} for each. We hook that call: sections the occlusion thread found fully hidden
 * are not added to the draw lists. Relictium's traversal, rebuilds and block entities are untouched.
 * <p>
 * Relictium only rebuilds its lists when the camera moves or something changes, so when a new occlusion result
 * would change our decision (e.g. you dig into a cave) we call its markDirty() to make it rebuild.
 * Render thread only.
 */
public final class TerrainCuller {
    private static Runnable markDirty;

    // collected during the current Relictium list rebuild
    private static boolean collecting;
    private static final LongArrayList curKeys = new LongArrayList();
    private static final DoubleArrayList curBoxes = new DoubleArrayList();
    private static final LongOpenHashSet curSkipped = new LongOpenHashSet();
    private static final DoubleArrayList curSkippedBoxes = new DoubleArrayList();

    // decision of the last finished rebuild
    private static long[] lastKeys = new long[0];
    private static LongOpenHashSet lastSkipped = new LongOpenHashSet();
    private static double[] lastSkippedBoxes = new double[0];
    private static boolean lastActive;
    private static OcclusionCuller.KeyedResult lastCheckedResult;

    public static int sectionsConsidered, sectionsSkipped;

    public static boolean isActive() {
        return SimplifyConfig.enabled && SimplifyConfig.OCCLUSION.enabled && SimplifyConfig.OCCLUSION.cullTerrain;
    }

    /** Called by the Relictium mixin with a way to force a list rebuild. */
    public static void setDirtyHook(Runnable r) {
        markDirty = r;
    }

    /** Relictium is about to add a section to its draw lists. Return true to skip it. */
    public static boolean shouldSkip(int originX, int originY, int originZ,
                                     float x1, float y1, float z1, float x2, float y2, float z2) {
        if (!collecting) {
            collecting = true;
            curKeys.clear();
            curBoxes.clear();
            curSkipped.clear();
            curSkippedBoxes.clear();
        }
        if (!isActive()) {
            return false;
        }
        // Relictium's bounds are loose frustum bounds, shifted half a block down (block indices -0.5 .. +0.5).
        // Convert to the exact block extent: [firstBlock, lastBlock + 1].
        x1 += 0.5f;
        y1 += 0.5f;
        z1 += 0.5f;
        x2 += 0.5f;
        y2 += 0.5f;
        z2 += 0.5f;
        // Empty/invalid geometry bounds: fall back to the full section.
        if (!(x2 > x1) || !(y2 > y1) || !(z2 > z1) || Float.isInfinite(x1) || Float.isInfinite(x2)) {
            x1 = originX;
            y1 = originY;
            z1 = originZ;
            x2 = originX + 16;
            y2 = originY + 16;
            z2 = originZ + 16;
        }
        long key = pack(originX >> 4, originY >> 4, originZ >> 4);
        curKeys.add(key);
        curBoxes.add(x1);
        curBoxes.add(y1);
        curBoxes.add(z1);
        curBoxes.add(x2);
        curBoxes.add(y2);
        curBoxes.add(z2);

        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        OcclusionCuller.KeyedResult r = occ.sectionResult();
        boolean skip = r != null && occ.isFresh(r) && r.hidden.contains(key);
        if (skip) {
            curSkipped.add(key);
            curSkippedBoxes.add(x1);
            curSkippedBoxes.add(y1);
            curSkippedBoxes.add(z1);
            curSkippedBoxes.add(x2);
            curSkippedBoxes.add(y2);
            curSkippedBoxes.add(z2);
        }
        return skip;
    }

    /** Start of every frame. */
    public static void beginFrame() {
        if (collecting) {
            // A Relictium rebuild happened last frame: hand its sections to the culling thread.
            collecting = false;
            lastKeys = curKeys.toLongArray();
            lastSkipped = new LongOpenHashSet(curSkipped);
            lastSkippedBoxes = curSkippedBoxes.toDoubleArray();
            sectionsConsidered = lastKeys.length;
            sectionsSkipped = lastSkipped.size();
            if (isActive()) {
                OcclusionCuller.INSTANCE.publishSections(
                        new OcclusionCuller.KeyedTargets(lastKeys, curBoxes.toDoubleArray(), lastKeys.length));
            }
        }

        boolean active = isActive();
        if (active != lastActive) {
            lastActive = active;
            requestRebuild(); // turning it on or off changes every decision
            if (!active) {
                OcclusionCuller.INSTANCE.publishSections(null);
            }
            return;
        }
        if (!active) {
            return;
        }

        // New occlusion result: rebuild Relictium's lists only if it would change what we skip.
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        OcclusionCuller.KeyedResult r = occ.sectionResult();
        if (r == null || r == lastCheckedResult) {
            return;
        }
        lastCheckedResult = r;
        boolean fresh = occ.isFresh(r);
        for (long key : lastKeys) {
            boolean wouldSkip = fresh && r.hidden.contains(key);
            if (wouldSkip != lastSkipped.contains(key)) {
                requestRebuild();
                return;
            }
        }
    }

    public static void requestRebuild() {
        if (markDirty != null) {
            markDirty.run();
        }
    }

    /** Skipped section boxes from the last rebuild, 6 doubles each (for the cull-box debug view). */
    public static double[] skippedBoxes() {
        return lastSkippedBoxes;
    }

    static long pack(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42) | ((long) (z & 0x3FFFFF) << 20) | (long) (y & 0xFFFFF);
    }

    private TerrainCuller() {
    }
}
