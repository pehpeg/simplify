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
    /**
     * Sections a renderer left out of its lists itself because Simplify said they're hidden (VulkanMod-Next filters
     * upstream, so they never reach {@link #shouldSkip}). Still in view, still hidden: added to each frame's lists so
     * the culling thread keeps testing them and the stats count them.
     */
    private static final LongOpenHashSet externalHidden = new LongOpenHashSet();
    private static long externalVersion = Long.MIN_VALUE;

    /** Called by the upstream filter for every section it hides, with Simplify's decision version at the time. */
    public static void noteExternalHidden(long key, long version) {
        if (version != externalVersion) {
            externalVersion = version;
            externalHidden.clear();
        }
        externalHidden.add(key);
    }

    /** The upstream filter recomputed with this version and hid nothing (or Simplify is off). */
    public static void noteExternalVersion(long version) {
        if (version != externalVersion) {
            externalVersion = version;
            externalHidden.clear();
        }
    }
    private static LongOpenHashSet curSkipped = new LongOpenHashSet();
    private static final DoubleArrayList curSkippedBoxes = new DoubleArrayList();

    // decision of the last finished rebuild
    private static long[] lastKeys = new long[0];
    private static double viewAtListX, viewAtListY, viewAtListZ = 1;

    public static long[] lastKeys() {
        return lastKeys;
    }

    public static LongOpenHashSet lastSkipped() {
        return lastSkipped;
    }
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

    private static long frameCounter;

    /** Frame number (counts beginFrame calls). */
    public static long frame() {
        return frameCounter;
    }

    /** Start of every frame. */
    public static void beginFrame() {
        frameCounter++;
        long st = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.TERRAIN_FRAME);
        try {
            beginFrameImpl();
        } finally {
            com.simplify.client.bench.SelfTime.stop(st);
        }
    }

    private static void beginFrameImpl() {
        long now = System.currentTimeMillis();
        if (!externalHidden.isEmpty() && isActive()) {
            if (!collecting) {
                collecting = true;
                curKeys.clear();
                curSkipped.clear();
                curSkippedBoxes.clear();
                curWaiting = 0;
            }
            for (long k : externalHidden) {
                if (curSkipped.add(k)) {
                    curKeys.add(k);
                }
            }
        }
        if (collecting) {
            collecting = false;
            lastRebuildMs = now;
            // keep the same array when the in-view list didn't change (no copy, and the culling thread can tell)
            int n = curKeys.size();
            boolean same = n == lastKeys.length;
            for (int i = 0; same && i < n; i++) {
                same = curKeys.getLong(i) == lastKeys[i];
            }
            if (!same) {
                lastKeys = curKeys.toLongArray();
                OcclusionCuller.INSTANCE.publishInView(lastKeys); // the culling thread turns it into a set
            }
            LongOpenHashSet t = lastSkipped; // swap instead of copying
            lastSkipped = curSkipped;
            curSkipped = t;
            lastSkippedBoxes = SimplifyConfig.DEBUG.cullBoxes ? curSkippedBoxes.toDoubleArray() : EMPTY;
            sectionsConsidered = lastKeys.length;
            listsSinceActive++;
            sectionsSkipped = lastSkipped.size();
            sectionsWaiting = curWaiting;
        }

        boolean active = isActive();
        if (active != lastActive) {
            lastActive = active;
            listsSinceActive = 0;
            requestRebuild(); // switching on/off changes every decision
            if (!active) {
                OcclusionCuller.INSTANCE.publishSections(null);
                lastSkippedBoxes = EMPTY;
            }
            // Hand over the section list again when switched back on (it used to be skipped as "unchanged", so after
            // turning culling off and on nothing got tested until the list changed - e.g. standing still).
            gatheredKeys = null;
            gatheredBoxes = null;
            lastGatherMs = 0;
            return;
        }
        if (!active) {
            return;
        }

        // Fog culling depends on the fog distance and where you look: redo the lists when either changes.
        if (FogTracker.needsRebuild()) {
            requestRebuild();
        }
        // View culling: sections hidden because they're only visible off screen depend on where you look
        if (SimplifyConfig.OCCLUSION.viewCulling) {
            double dot = FogTracker.lookX * viewAtListX + FogTracker.lookY * viewAtListY + FogTracker.lookZ * viewAtListZ;
            if (dot < 0.9986) { // ~3 degrees
                viewAtListX = FogTracker.lookX;
                viewAtListY = FogTracker.lookY;
                viewAtListZ = FogTracker.lookZ;
                requestRebuild();
            }
        }

        // Every 250 ms, hand the culling thread every section with geometry around the camera, in all directions.
        if (source != null && now - lastGatherMs >= 250) {
            lastGatherMs = now;
            gatherAll();
        }

        // Things only waiting to be hidden: a rebuild that happens anyway (you move or turn) applies them for free.
        // Only when nothing has rebuilt for half a second do we ask for one (a full list rebuild is not free at 32 chunks).
        if (pendingHide) {
            if (lastRebuildMs > pendingHideSince) {
                pendingHide = false;
            } else if (now - lastRebuildMs >= (com.simplify.SimplifyConfig.OCCLUSION.strictCulling ? 60 : 500) && now - pendingHideSince >= 30) {
                pendingHide = false;
                requestRebuild();
            }
        }

        // New results: rebuild Relictium's lists now if something must appear.
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        int version = occ.sectionResultVersion();
        if (version == lastCheckedVersion) {
            return;
        }
        lastCheckedVersion = version;
        boolean hide = false;
        for (long key : lastKeys) {
            boolean skipped = lastSkipped.contains(key);
            boolean wouldSkip = occ.isSectionHidden(key, centerX(key), centerY(key), centerZ(key));
            if (!wouldSkip && skipped) {
                pendingHide = false;
                requestRebuild(); // something must appear: rebuild now
                return;
            }
            hide |= wouldSkip && !skipped;
        }
        if (hide && !pendingHide) {
            pendingHide = true;
            pendingHideSince = now;
        }
    }

    private static final double[] EMPTY = new double[0];
    private static long lastRebuildMs;
    /** Chunk lists built since culling was (re)activated: the counters mean something only after the first. */
    public static int listsSinceActive;
    private static boolean pendingHide;

    public static double centerX(long key) {
        return ((((int) (key >>> 42)) << 10) >> 10) * 16 + 8;
    }

    public static double centerZ(long key) {
        return ((((int) ((key >>> 20) & 0x3FFFFF)) << 10) >> 10) * 16 + 8;
    }

    public static double centerY(long key) {
        return ((((int) (key & 0xFFFFF)) << 12) >> 12) * 16 + 8;
    }

    private static void gatherAll() {
        long st = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.SECTION_SCAN);
        try {
            gatherAllImpl();
        } finally {
            com.simplify.client.bench.SelfTime.stop(st);
        }
    }

    // reused every scan: no garbage while nothing changes
    private static final LongArrayList G_KEYS = new LongArrayList();
    private static final DoubleArrayList G_BOXES = new DoubleArrayList();
    private static double gcx, gcy, gcz, gr2;
    private static final SectionVisitor GATHER = (ox, oy, oz, x1, y1, z1, x2, y2, z2) -> {
        double dx = ox + 8 - gcx, dy = oy + 8 - gcy, dz = oz + 8 - gcz;
        if (dx * dx + dy * dy + dz * dz <= gr2) {
            G_KEYS.add(pack(ox >> 4, oy >> 4, oz >> 4));
            exactBounds(ox, oy, oz, x1, y1, z1, x2, y2, z2, G_BOXES);
        }
    };

    private static void gatherAllImpl() {
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        gcx = occ.camX();
        gcy = occ.camY();
        gcz = occ.camZ();
        double range = SimplifyConfig.OCCLUSION.terrainRangeBlocks() + 16;
        gr2 = range * range;
        G_KEYS.clear();
        G_BOXES.clear();
        try {
            source.forEach(GATHER);
        } catch (Throwable t) {
            return; // Relictium reloading its renderer; try again next time
        }
        int n = G_KEYS.size();
        long[] pk = gatheredKeys;
        double[] pb = gatheredBoxes;
        boolean same = pk != null && pk.length == n && pb.length == G_BOXES.size() && occ.hasSections();
        for (int i = 0; same && i < n; i++) {
            same = G_KEYS.getLong(i) == pk[i];
        }
        for (int i = 0; same && i < pb.length; i++) {
            same = G_BOXES.getDouble(i) == pb[i];
        }
        if (same) {
            return; // same sections as last time: nothing allocated, and the culling thread doesn't rescan
        }
        long[] k = G_KEYS.toLongArray();
        double[] b = G_BOXES.toDoubleArray();
        gatheredKeys = k;
        gatheredBoxes = b;
        occ.publishSections(new OcclusionCuller.KeyedTargets(k, b, n));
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

    public static long pack(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42) | ((long) (z & 0x3FFFFF) << 20) | (long) (y & 0xFFFFF);
    }

    private TerrainCuller() {
    }
}
