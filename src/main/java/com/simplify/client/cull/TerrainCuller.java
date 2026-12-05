package com.simplify.client.cull;

import com.simplify.SimplifyConfig;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/**
 * Cave/terrain culling layered on Relictium.
 * <p>
 * Relictium's visibility graph and frustum decide which 16^3 sections can be seen, then call
 * {@code addChunkToRenderLists} for each. We hook that call and skip sections the occlusion thread found fully hidden.
 * Relictium's traversal, rebuilds and block entities are untouched.
 * <p>
 * The occlusion thread is fed <b>every</b> section with geometry around the camera (not only the ones currently in
 * view), so results already exist when you turn around. Each result remembers where it was computed from; see
 * {@link OcclusionCuller#isSectionHidden}.
 * <p>
 * Relictium only rebuilds its lists when the camera moves or something changes, so when new results would change a
 * decision we call its markDirty(). Render thread only.
 */
public final class TerrainCuller {

    /** Supplied by the Relictium mixin: visits every loaded section that has geometry. */
    public interface SectionSource {
        void forEach(SectionVisitor v);
    }

    public interface SectionVisitor {
        void visit(int originX, int originY, int originZ, float x1, float y1, float z1, float x2, float y2, float z2);
    }

    private static Runnable markDirty;
    private static SectionSource source;
    private static long lastGatherMs;

    // collected during the current Relictium list rebuild
    private static boolean collecting;
    private static final LongArrayList curKeys = new LongArrayList();
    private static final DoubleArrayList curCenters = new DoubleArrayList();
    private static final LongOpenHashSet curSkipped = new LongOpenHashSet();
    private static final DoubleArrayList curSkippedBoxes = new DoubleArrayList();

    // decision of the last finished rebuild
    private static long[] lastKeys = new long[0];
    private static double[] lastCenters = new double[0];
    private static LongOpenHashSet lastSkipped = new LongOpenHashSet();
    private static double[] lastSkippedBoxes = new double[0];
    private static boolean lastActive;
    private static int lastCheckedVersion = -1;

    public static int sectionsConsidered, sectionsSkipped;
    /** In view, last tested hidden, but the camera has since moved too far: drawn until re-tested. */
    public static int sectionsWaiting;
    private static int curWaiting;

    public static boolean isActive() {
        return SimplifyConfig.enabled && SimplifyConfig.OCCLUSION.enabled && SimplifyConfig.OCCLUSION.cullTerrain;
    }

    /** Called by the Relictium mixin. */
    public static void setHooks(Runnable dirty, SectionSource src) {
        markDirty = dirty;
        source = src;
    }

    /** Converts Relictium's loose frustum bounds into exact block bounds (6 doubles appended to out). */
    static void exactBounds(int ox, int oy, int oz, float x1, float y1, float z1, float x2, float y2, float z2,
                            DoubleArrayList out) {
        // Relictium's bounds are shifted half a block down (block indices -0.5 .. +0.5): convert to [first, last + 1].
        x1 += 0.5f;
        y1 += 0.5f;
        z1 += 0.5f;
        x2 += 0.5f;
        y2 += 0.5f;
        z2 += 0.5f;
        if (!(x2 > x1) || !(y2 > y1) || !(z2 > z1) || Float.isInfinite(x1) || Float.isInfinite(x2)) {
            x1 = ox;
            y1 = oy;
            z1 = oz;
            x2 = ox + 16;
            y2 = oy + 16;
            z2 = oz + 16;
        }
        out.add(x1);
        out.add(y1);
        out.add(z1);
        out.add(x2);
        out.add(y2);
        out.add(z2);
    }

    /** Relictium is about to add a section to its draw lists. Return true to skip it. */
    public static boolean shouldSkip(int originX, int originY, int originZ,
                                     float x1, float y1, float z1, float x2, float y2, float z2) {
        long t = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.TERRAIN_LISTS);
        try {
            return shouldSkipImpl(originX, originY, originZ, x1, y1, z1, x2, y2, z2);
        } finally {
            com.simplify.client.bench.SelfTime.stop(t);
        }
    }

    private static boolean shouldSkipImpl(int originX, int originY, int originZ,
                                          float x1, float y1, float z1, float x2, float y2, float z2) {
        if (!collecting) {
            collecting = true;
            curKeys.clear();
            curCenters.clear();
            curSkipped.clear();
            curSkippedBoxes.clear();
            curWaiting = 0;
        }
        if (!isActive()) {
            return false;
        }
        long key = pack(originX >> 4, originY >> 4, originZ >> 4);
        double mx = originX + 8, my = originY + 8, mz = originZ + 8;
        curKeys.add(key);
        curCenters.add(mx);
        curCenters.add(my);
        curCenters.add(mz);
        if (OcclusionCuller.INSTANCE.isSectionHidden(key, mx, my, mz)) {
            curSkipped.add(key);
            if (SimplifyConfig.DEBUG.cullBoxes) {
                exactBounds(originX, originY, originZ, x1, y1, z1, x2, y2, z2, curSkippedBoxes);
            }
            return true;
        }
        if (OcclusionCuller.INSTANCE.hasHiddenResult(key)) {
            curWaiting++;
        }
        return false;
    }

    /** Start of every frame. */
    public static void beginFrame() {
        long st = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.TERRAIN_FRAME);
        try {
            beginFrameImpl();
        } finally {
            com.simplify.client.bench.SelfTime.stop(st);
        }
    }

    private static void beginFrameImpl() {
        if (collecting) {
            collecting = false;
            lastKeys = curKeys.toLongArray();
            lastCenters = curCenters.toDoubleArray();
            lastSkipped = new LongOpenHashSet(curSkipped);
            lastSkippedBoxes = curSkippedBoxes.toDoubleArray();
            sectionsConsidered = lastKeys.length;
            sectionsSkipped = lastSkipped.size();
            sectionsWaiting = curWaiting;
            OcclusionCuller.INSTANCE.publishInView(lastKeys); // the culling thread turns it into a set
        }

        boolean active = isActive();
        if (active != lastActive) {
            lastActive = active;
            requestRebuild(); // switching on/off changes every decision
            if (!active) {
                OcclusionCuller.INSTANCE.publishSections(null);
                lastSkippedBoxes = new double[0];
            }
            return;
        }
        if (!active) {
            return;
        }

        // Every 250 ms, hand the culling thread every section with geometry around the camera, in all directions.
        long now = System.currentTimeMillis();
        if (source != null && now - lastGatherMs >= 250) {
            lastGatherMs = now;
            gatherAll();
        }

        // New results: rebuild Relictium's lists if they would change what we skip.
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        int version = occ.sectionResultVersion();
        if (version == lastCheckedVersion) {
            return;
        }
        boolean hide = false;
        for (int i = 0; i < lastKeys.length; i++) {
            boolean wouldSkip = occ.isSectionHidden(lastKeys[i], lastCenters[i * 3], lastCenters[i * 3 + 1], lastCenters[i * 3 + 2]);
            boolean skipped = lastSkipped.contains(lastKeys[i]);
            if (!wouldSkip && skipped) {
                // something must appear: rebuild now
                lastCheckedVersion = version;
                pendingHideSince = 0;
                requestRebuild();
                return;
            }
            hide |= wouldSkip && !skipped;
        }
        if (!hide) {
            lastCheckedVersion = version;
            pendingHideSince = 0;
            return;
        }
        // Only more things to hide: batch them (a Relictium list rebuild costs main-thread time), at most ~7x a second.
        if (pendingHideSince == 0) {
            pendingHideSince = now;
        }
        if (now - pendingHideSince >= 150) {
            lastCheckedVersion = version;
            pendingHideSince = 0;
            requestRebuild();
        }
    }

    private static void gatherAll() {
        long st = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.SECTION_SCAN);
        try {
            gatherAllImpl();
        } finally {
            com.simplify.client.bench.SelfTime.stop(st);
        }
    }

    private static void gatherAllImpl() {
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        final double cx = occ.camX(), cy = occ.camY(), cz = occ.camZ();
        final double range = SimplifyConfig.OCCLUSION.terrainRangeBlocks() + 16;
        final double r2 = range * range;
        final LongArrayList keys = new LongArrayList();
        final DoubleArrayList boxes = new DoubleArrayList();
        try {
            source.forEach((ox, oy, oz, x1, y1, z1, x2, y2, z2) -> {
                double dx = ox + 8 - cx, dy = oy + 8 - cy, dz = oz + 8 - cz;
                if (dx * dx + dy * dy + dz * dz <= r2) {
                    keys.add(pack(ox >> 4, oy >> 4, oz >> 4));
                    exactBounds(ox, oy, oz, x1, y1, z1, x2, y2, z2, boxes);
                }
            });
        } catch (Throwable t) {
            return; // Relictium reloading its renderer; try again next time
        }
        long[] k = keys.toLongArray();
        double[] b = boxes.toDoubleArray();
        if (java.util.Arrays.equals(k, gatheredKeys) && java.util.Arrays.equals(b, gatheredBoxes)) {
            return; // same sections as last time: don't make the culling thread rescan
        }
        gatheredKeys = k;
        gatheredBoxes = b;
        occ.publishSections(new OcclusionCuller.KeyedTargets(k, b, keys.size()));
    }

    private static long[] gatheredKeys;
    private static double[] gatheredBoxes;
    private static long pendingHideSince;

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
