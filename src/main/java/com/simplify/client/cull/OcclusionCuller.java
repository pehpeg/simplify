package com.simplify.client.cull;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.entity.Entity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.world.chunk.Chunk;

import java.util.List;

/**
 * Asynchronous raycast occlusion culling.
 * <p>
 * Three kinds of targets are tested on one background thread, all against the same per-pass block opacity cache:
 * <ul>
 *   <li><b>objects</b>: entities and block entities, published by the client thread once per tick;</li>
 *   <li><b>particle cells</b>: small grid cells that currently contain particles, published once per tick;</li>
 *   <li><b>terrain sections</b>: the 16^3 sections Relictium decided to draw, published after each of its list rebuilds.</li>
 * </ul>
 * Rays are voxel walks (Amanatides &amp; Woo DDA) from the camera to sample points on each box. If every ray
 * hits an opaque full cube first, the target is hidden. The render thread only ever reads published results,
 * so a frame never waits on this work.
 * <p>
 * Keyed results (particles, terrain) remember the camera position they were computed from. If the camera has
 * since drifted further than {@code occlusion.maxCameraDrift}, the result is ignored and everything is shown
 * until the next pass catches up, so moving never reveals holes.
 * <p>
 * <b>Freeze</b>: while frozen, the camera used for culling stops following the player. Fly around (ideally in
 * wireframe) to see exactly what was culled from the frozen viewpoint.
 */
public final class OcclusionCuller implements Runnable {
    public static final OcclusionCuller INSTANCE = new OcclusionCuller();

    private static final class Snapshot {
        final Cullable[] targets;
        final double[] boxes; // 6 doubles per target
        final int size;

        Snapshot(Cullable[] targets, double[] boxes, int size) {
            this.targets = targets;
            this.boxes = boxes;
            this.size = size;
        }
    }

    /** A set of keyed boxes (particle cells or terrain sections) to test. */
    public static final class KeyedTargets {
        final long[] keys;
        final double[] boxes;
        final int size;

        public KeyedTargets(long[] keys, double[] boxes, int size) {
            this.keys = keys;
            this.boxes = boxes;
            this.size = size;
        }
    }

    /** Hidden keys from one pass, plus the camera position they were computed from. */
    public static final class KeyedResult {
        public final LongOpenHashSet hidden;
        public final double camX, camY, camZ;
        public final int tested;

        KeyedResult(LongOpenHashSet hidden, double camX, double camY, double camZ, int tested) {
            this.hidden = hidden;
            this.camX = camX;
            this.camY = camY;
            this.camZ = camZ;
            this.tested = tested;
        }
    }

    private volatile WorldClient world;
    private volatile Snapshot snapshot;
    private volatile KeyedTargets particleCells;
    private volatile KeyedTargets sections;
    private volatile KeyedResult particleResult;

    /** Terrain: one result per section, each remembering the camera it was computed from. */
    /**
     * Hidden/visible as seen from every point of a path segment: from the camera at test time to where it is
     * predicted to be shortly after (start == end when not moving).
     */
    private static final class SectionResult {
        final boolean hidden;
        final boolean deep; // hidden behind >= buriedDepth solid blocks on every tested line of sight
        final float parallax; // how far the camera may move off the tested path before a line of sight could open
        final double camX, camY, camZ;   // path start
        final double endX, endY, endZ;   // path end
        final long nanos;
        /** Visible results: the point a clear line of sight reached (debug), and why: 0 ray, 1 close by, 2 too far to test. */
        float wx, wy, wz;
        byte witness = -1;
        /** Visible, but only from directions outside the view (looking along vl at test time): not on screen. */
        boolean viewHidden;
        float vlx, vly, vlz;

        SectionResult(boolean hidden, boolean deep, float parallax, double camX, double camY, double camZ, double endX, double endY, double endZ, long nanos) {
            this.hidden = hidden;
            this.deep = hidden && deep;
            this.parallax = parallax;
            this.camX = camX;
            this.camY = camY;
            this.camZ = camZ;
            this.endX = endX;
            this.endY = endY;
            this.endZ = endZ;
            this.nanos = nanos;
        }

        double segmentLength() {
            double sx = endX - camX, sy = endY - camY, sz = endZ - camZ;
            return Math.sqrt(sx * sx + sy * sy + sz * sz);
        }

        /** Distance from p to the segment start..end. */
        double distanceTo(double px, double py, double pz) {
            double sx = endX - camX, sy = endY - camY, sz = endZ - camZ;
            double len2 = sx * sx + sy * sy + sz * sz;
            double t = 0;
            if (len2 > 1e-9) {
                t = ((px - camX) * sx + (py - camY) * sy + (pz - camZ) * sz) / len2;
                t = t < 0 ? 0 : (t > 1 ? 1 : t);
            }
            double qx = camX + sx * t - px, qy = camY + sy * t - py, qz = camZ + sz * t - pz;
            return Math.sqrt(qx * qx + qy * qy + qz * qz);
        }
    }

    private volatile LongOpenHashSet inViewSections = new LongOpenHashSet();

    // --- what can change a result: camera movement (parallax tolerance) and sight-blocking blocks changing
    /** Sight-blocking changes from the client world: {x, y, z, radius}. */
    private final java.util.concurrent.ConcurrentLinkedQueue<double[]> worldChanges = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Sections whose result may be outdated by a world change (culling thread only). */
    private final LongOpenHashSet dirty = new LongOpenHashSet();
    private boolean allDirty;
    // last full scan, to skip scanning when nothing at all changed
    private KeyedTargets scannedSecs;
    private LongOpenHashSet scannedView;
    private double scanX = Double.NaN, scanY, scanZ;
    private boolean backlog = true;
    private boolean scannedAtRest;
    private long[] orderBuf = new long[0];
    private long lastSafetyScan;

    /** A block that blocks sight appeared or disappeared (or a chunk region was (re)loaded). Any thread. */
    public void worldChanged(double x, double y, double z, double radius) {
        VisibilityFlood.Result fl = flood;
        if (fl != null) {
            double r = radius < 0 ? 1e9 : radius;
            if (x + r >= fl.x0 && x - r <= fl.x1 + 1 && y + r >= fl.y0 && y - r <= fl.y1 + 1 && z + r >= fl.z0 && z - r <= fl.z1 + 1) {
                floodStamp.incrementAndGet();
            }
        }
        OccluderMap.Result m = map;
        if (m != null) {
            double dx = x - m.cx, dy = y - m.cy, dz = z - m.cz;
            double reach = SimplifyConfig.OCCLUSION.occluderRange + 32 + radius;
            if (dx * dx + dy * dy + dz * dz <= reach * reach) {
                mapStamp.incrementAndGet(); // the current map may no longer be right: not used until redone
            }
        }
        if (worldChanges.size() < 4096) {
            worldChanges.add(new double[]{x, y, z, radius});
        } else {
            worldChanges.clear();
            worldChanges.add(new double[]{x, y, z, -1}); // too many: re-test everything (low priority)
        }
    }

    private volatile long[] inViewKeys;
    private long[] inViewKeysBuilt;

    /** Sections Relictium drew (or would draw) in the last list rebuild: re-tested first. Main thread, no copying. */
    public void publishInView(long[] keys) {
        inViewKeys = keys;
    }

    /** Culling thread: the in-view set, rebuilt only when a new list was published. */
    private LongOpenHashSet inViewSet() {
        long[] k = inViewKeys;
        if (k != null && k != inViewKeysBuilt) {
            inViewKeysBuilt = k;
            inViewSections = new LongOpenHashSet(k);
        }
        return inViewSections;
    }

    /**
     * Hidden results only, as a primitive-keyed map published by the culling thread whenever results change.
     * The main thread checks thousands of sections per list rebuild: a lookup here has no boxing or locking.
     */
    private volatile Long2ObjectOpenHashMap<SectionResult> hiddenSnapshot = new Long2ObjectOpenHashMap<>();
    private int snapshotVersion = -1;

    private void publishHiddenSnapshot() {
        if (snapshotVersion == sectionResultVersion) {
            return;
        }
        snapshotVersion = sectionResultVersion;
        Long2ObjectOpenHashMap<SectionResult> m = new Long2ObjectOpenHashMap<>(Math.max(16, sectionsHiddenKnown + 64));
        for (java.util.Map.Entry<Long, SectionResult> e : sectionResults.entrySet()) {
            if (e.getValue().hidden || e.getValue().viewHidden) {
                m.put((long) e.getKey(), e.getValue());
            }
        }
        hiddenSnapshot = m;
    }

    private final java.util.concurrent.ConcurrentHashMap<Long, SectionResult> sectionResults = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile int sectionResultVersion;
    private volatile boolean camInsideOpaqueNow;
    /** Camera inside a solid block this pass (see walk). */
    private volatile boolean camInSolid;
    private boolean lastPassInSolid;
    private long solidSince;
    private volatile float lastTerrainMs;
    private volatile int lastTerrainTested, lastTerrainQueued, lastTerrainWorkers, sectionsKnown, sectionsHiddenKnown, sectionsBuriedKnown, lastOrigins = 1;

    public int lastOrigins() {
        return lastOrigins;
    }
    private java.util.concurrent.ExecutorService workers;
    private int workerCount;

    private volatile double camX, camY, camZ;
    private volatile boolean camValid;
    private volatile boolean frozen;

    private volatile float lastPassMs;
    private volatile int lastObjects, lastObjectsHidden;
    private Thread thread;

    // Block opacity: shared per-section bit masks (OpacityCache), kept until blocks change.
    private volatile int passId;

    private void resetCacheIfNewPass() {
    }

    /**
     * Test audit (slow, main thread): of the sections in view that are being drawn, how many does an exact ray test
     * from the camera's current point prove hidden? Returns {drawn, provenHidden, provenHiddenWithin64}.
     */
    public int[] auditDrawn(WorldClient w, long[] keys, it.unimi.dsi.fastutil.longs.LongSet skipped) {
        int drawn = 0, hid = 0, hidNear = 0;
        double cx = camX, cy = camY, cz = camZ;
        double[] b = new double[6];
        for (long key : keys) {
            if (skipped.contains(key)) {
                continue;
            }
            drawn++;
            double mx = TerrainCuller.centerX(key), my = TerrainCuller.centerY(key), mz = TerrainCuller.centerZ(key);
            b[0] = mx - 8;
            b[1] = my - 8;
            b[2] = mz - 8;
            b[3] = mx + 8;
            b[4] = my + 8;
            b[5] = mz + 8;
            int[] depth = depthState.get();
            depth[0] = 0;
            depth[1] = 0;
            depth[2] = 0;
            tolState.get()[0] = Double.MAX_VALUE;
            if (!isSectionVisible(w, cx, cy, cz, b, 0)) {
                hid++;
                double dx = mx - cx, dy = my - cy, dz = mz - cz;
                if (dx * dx + dy * dy + dz * dz < 64 * 64) {
                    hidNear++;
                }
            }
        }
        return new int[]{drawn, hid, hidNear};
    }

    /** Player on foot (not flying, gliding or riding): it can't keep moving up or down for long. */
    private volatile boolean groundBound;

    public void setGroundBound(boolean b) {
        groundBound = b;
    }

    private OcclusionCuller() {
    }

    // ------------------------------------------------------------------ camera / freeze

    private volatile double velX, velY, velZ;
    private long lastCamNanos;

    public void setCamera(double x, double y, double z) {
        if (frozen && camValid) {
            velX = velY = velZ = 0;
            return;
        }
        long now = System.nanoTime();
        if (camValid && lastCamNanos != 0) {
            double dt = (now - lastCamNanos) / 1e9;
            if (dt > 1e-4 && dt < 0.5) {
                // smoothed camera velocity (blocks/s), ~0.15 s time constant
                double a = Math.min(1.0, dt / 0.15);
                double jump = Math.abs(x - camX) + Math.abs(y - camY) + Math.abs(z - camZ);
                if (jump < 64) { // ignore teleports
                    velX += ((x - camX) / dt - velX) * a;
                    velY += ((y - camY) / dt - velY) * a;
                    velZ += ((z - camZ) / dt - velZ) * a;
                }
            }
        }
        lastCamNanos = now;
        camX = x;
        camY = y;
        camZ = z;
        camValid = true;
    }

    public double speed() {
        return Math.sqrt(velX * velX + velY * velY + velZ * velZ);
    }

    public boolean isFrozen() {
        return frozen;
    }

    public void setFrozen(boolean f) {
        frozen = f;
    }

    // where the frozen camera was looking (debug view)
    public volatile double frozenLookX, frozenLookY, frozenLookZ = 1;
    public volatile float frozenFov = 70, frozenAspect = 16f / 9f;

    public void setFrozenView(double lx, double ly, double lz, float fovDeg, float aspect) {
        frozenLookX = lx;
        frozenLookY = ly;
        frozenLookZ = lz;
        frozenFov = fovDeg;
        frozenAspect = aspect;
    }

    /**
     * Frozen: sections outside the frozen camera's view (what it would have had on screen) aren't drawn either, so
     * the frozen view shows exactly what that camera would draw. A little wider than the screen for safety.
     */
    public boolean outsideFrozenView(long key) {
        if (!frozen) {
            return false;
        }
        double fx = frozenLookX, fy = frozenLookY, fz = frozenLookZ;
        double fl = Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (fl < 1e-6) {
            return false;
        }
        fx /= fl;
        fy /= fl;
        fz /= fl;
        double rx = -fz, rz = fx, rl = Math.sqrt(rx * rx + rz * rz);
        if (rl < 1e-4) {
            rx = 1;
            rz = 0;
            rl = 1;
        }
        rx /= rl;
        rz /= rl;
        double ux = -rz * fy, uy = rz * fx - rx * fz, uz = rx * fy;
        double tanV = Math.tan(Math.toRadians(frozenFov) / 2) * 1.1 + 0.02, tanH = tanV * frozenAspect;
        double x0 = TerrainCuller.centerX(key) - 8 - camX, y0 = TerrainCuller.centerY(key) - 8 - camY, z0 = TerrainCuller.centerZ(key) - 8 - camZ;
        boolean o0 = true, o1 = true, o2 = true, o3 = true, o4 = true;
        for (int c = 0; c < 8; c++) {
            double px = x0 + ((c & 1) * 16), py = y0 + ((c >> 1 & 1) * 16), pz = z0 + ((c >> 2 & 1) * 16);
            double f = px * fx + py * fy + pz * fz, r = px * rx + pz * rz, u = px * ux + py * uy + pz * uz;
            o0 &= f <= 0;
            o1 &= r > tanH * f;
            o2 &= -r > tanH * f;
            o3 &= u > tanV * f;
            o4 &= -u > tanV * f;
        }
        return o0 || o1 || o2 || o3 || o4;
    }

    /** Section keys the culling thread works on (all directions around the culling camera), or null. */
    public long[] sectionKeys() {
        KeyedTargets t = sections;
        if (t == null) {
            return null;
        }
        return t.size == t.keys.length ? t.keys : java.util.Arrays.copyOf(t.keys, t.size);
    }

    public double camX() {
        return camX;
    }

    public double camY() {
        return camY;
    }

    public double camZ() {
        return camZ;
    }

    /** True if a keyed result was computed close enough to the current culling camera to be trusted. */
    public boolean isFresh(KeyedResult r) {
        if (r == null || !camValid) {
            return false;
        }
        double d = SimplifyConfig.OCCLUSION.maxCameraDrift;
        double dx = r.camX - camX, dy = r.camY - camY, dz = r.camZ - camZ;
        return dx * dx + dy * dy + dz * dz <= d * d;
    }

    public void clear() {
        snapshot = null;
        particleCells = null;
        sections = null;
        particleResult = null;
        sectionResults.clear();
        hiddenSnapshot = new Long2ObjectOpenHashMap<>();
        world = null;
        if (!frozen) {
            camValid = false; // keep the frozen viewpoint across an off/on toggle
        }
    }

    /** World unload: also drop the freeze. */
    public void reset() {
        frozen = false;
        clear();
        OpacityCache.clear();
    }

    // ------------------------------------------------------------------ stats

    public float lastPassMillis() {
        return lastPassMs;
    }

    public int lastPassTargets() {
        return lastObjects;
    }

    public int lastObjectsHidden() {
        return lastObjectsHidden;
    }

    public KeyedResult particleResult() {
        return particleResult;
    }

    /** Bumped whenever a section's hidden/visible state changes. */
    public int sectionResultVersion() {
        return sectionResultVersion + mapVersion.get();
    }

    public float lastTerrainMillis() {
        return lastTerrainMs;
    }

    public int lastTerrainTested() {
        return lastTerrainTested;
    }

    public int lastTerrainQueued() {
        return lastTerrainQueued;
    }

    public int terrainWorkers() {
        return lastTerrainWorkers;
    }

    public int sectionsKnown() {
        return sectionsKnown;
    }

    public int sectionsHiddenKnown() {
        return sectionsHiddenKnown;
    }

    /**
     * Should this section be treated as hidden right now? Only if its latest result says hidden and the camera hasn't
     * moved too far from where that result was computed. The allowed movement grows with the section's distance:
     * moving one block changes almost nothing about what's visible 100 blocks away.
     */
    /** Sections hidden at the camera position where the culling thread last looked while you stood still. */
    private static final class SkipSet {
        final LongOpenHashSet keys;
        final double x, y, z;
        final int version;

        SkipSet(LongOpenHashSet keys, double x, double y, double z, int version) {
            this.keys = keys;
            this.x = x;
            this.y = y;
            this.z = z;
            this.version = version;
        }
    }

    private volatile SkipSet skipSet;
    private boolean skipSetFresh;

    // --- block-level flood fill around the camera (exact, movement-proof within its box; see VisibilityFlood)
    private final VisibilityFlood floodFill = new VisibilityFlood();
    private volatile VisibilityFlood.Result flood;
    /** Bumped when blocks change inside the current fill: a fill made before that isn't used any more. */
    private final java.util.concurrent.atomic.AtomicInteger floodStamp = new java.util.concurrent.atomic.AtomicInteger();
    private volatile int floodMadeAt = -1;

    /** New fill when the camera nears the edge of the current box or blocks changed in it. Occluder map thread. */
    private void updateFlood(WorldClient w, KeyedTargets secs, double cx, double cy, double cz, double vx, double vy, double vz) {
        SimplifyConfig.Occlusion oc = SimplifyConfig.OCCLUSION;
        if (!oc.floodFill) {
            flood = null;
            return;
        }
        double spd = Math.sqrt(vx * vx + vy * vy + vz * vz);
        double ux = spd > 1e-6 ? vx / spd : 0, uy = spd > 1e-6 ? vy / spd : 0, uz = spd > 1e-6 ? vz / spd : 0;
        if (groundBound) {
            uy = Math.max(-0.2, Math.min(0.2, uy));
        }
        int ccx = floor(cx), ccy = floor(cy), ccz = floor(cz);
        VisibilityFlood.Result f = flood;
        int st = floodStamp.get();
        // renew early enough that the next fill is ready before the camera leaves this one (~0.3 s of travel)
        int margin = Math.max(1, (int) Math.ceil(spd * 0.3));
        if (f == null || floodMadeAt != st || !f.coversWithMargin(ccx, ccy, ccz, margin)) {
            // box: the camera +-2 blocks, stretched ~0.8 s along the direction of travel (stopping at walls)
            double ahead = spd < 0.5 ? 0 : Math.min(spd * 0.8, 32);
            for (double a = 0.5; a <= ahead; a += 0.5) {
                if (isOpaque(w, floor(cx + ux * a), floor(cy + uy * a), floor(cz + uz * a))) {
                    ahead = Math.max(0, a - 0.5);
                    break;
                }
            }
            double ax = ux * ahead, ay = uy * ahead, az = uz * ahead;
            int m = 2;
            VisibilityFlood.Result nf = floodFill.compute(w,
                    Math.min(ccx, floor(cx + ax)) - m, Math.min(ccy, floor(cy + ay)) - m, Math.min(ccz, floor(cz + az)) - m,
                    Math.max(ccx, floor(cx + ax)) + m, Math.max(ccy, floor(cy + ay)) + m, Math.max(ccz, floor(cz + az)) + m,
                    oc.floodRadius);
            if (nf != null) {
                VisibilityFlood.computeFar(nf, secs); // everything further out, through the fill's outer surface
            }
            flood = nf;
            floodMadeAt = st;
            floodsMade++;
            mapVersion.incrementAndGet(); // the main thread re-checks its lists
        } else if (f.farFor != secs) {
            VisibilityFlood.computeFar(f, secs); // sections list changed: decide the new ones too
            mapVersion.incrementAndGet();
        }
    }

    /**
     * Changes whenever {@link #isSectionHidden} could give a different answer for some section: new test results, a new
     * occluder map or flood fill, the camera moving a quarter block, fog, freeze or the master switch. A renderer can
     * keep its filtered list for as long as this stays the same.
     */
    public long decisionVersion() {
        long h = sectionResultVersion;
        h = h * 31 + mapVersion.get();
        h = h * 31 + floodsMade;
        h = h * 31 + (long) Math.floor(camX * 4);
        h = h * 31 + (long) Math.floor(camY * 4);
        h = h * 31 + (long) Math.floor(camZ * 4);
        h = h * 31 + (frozen ? 1 : 0) + (camValid ? 2 : 0) + (SimplifyConfig.enabled ? 4 : 0) + (TerrainCuller.isActive() ? 8 : 0);
        h = h * 31 + Double.doubleToLongBits(FogTracker.terrainCutoff);
        return h;
    }

    /** Section (in section coordinates) unreachable through air from the camera, per the current flood fill. */
    public boolean sealedOff(int sx, int sy, int sz) {
        return camValid && SimplifyConfig.enabled && TerrainCuller.isActive() && floodState(TerrainCuller.pack(sx, sy, sz)) == 0;
    }

    public VisibilityFlood.Result floodResult() {
        return flood;
    }

    // --- occluder map (see OccluderMap): redone many times a second on its own thread, from where the camera will be
    private final OccluderMap occMap = new OccluderMap();
    private volatile OccluderMap.Result map, prevMap;
    private final java.util.concurrent.atomic.AtomicInteger mapStamp = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger mapVersion = new java.util.concurrent.atomic.AtomicInteger();
    private Thread mapThread;
    public volatile int mapsPerSecond, mapFailures, mapNulls, floodsMade;

    public OccluderMap.Result mapResult() {
        return map;
    }

    private boolean mapHides(long key, double x, double y, double z) {
        if (!SimplifyConfig.OCCLUSION.occluderMap) {
            return false;
        }
        int st = mapStamp.get();
        OccluderMap.Result m = map;
        if (SimplifyConfig.OCCLUSION.strictCulling) {
            // strict: the newest map decides, wherever the camera has got to since (a new one comes every few frames)
            if (m == null || m.stamp != st || !m.hidden.containsKey(key)) {
                return false;
            }
            double dx = x - m.cx, dy = y - m.cy, dz = z - m.cz;
            return dx * dx + dy * dy + dz * dz < 24 * 24; // (not after a teleport)
        }
        if (m != null && m.stamp == st && m.hides(key, x, y, z)) {
            return true;
        }
        m = prevMap;
        return m != null && m.stamp == st && m.hides(key, x, y, z);
    }

    private Thread floodThread;

    private void floodLoop() {
        while (true) {
            try {
                Thread.sleep(2);
                WorldClient w = world;
                KeyedTargets secs = sections;
                SimplifyConfig.Occlusion oc = SimplifyConfig.OCCLUSION;
                if (w == null || !camValid || !SimplifyConfig.enabled || !oc.enabled || !oc.cullTerrain || secs == null) {
                    flood = null;
                    Thread.sleep(50);
                    continue;
                }
                double cx = camX, cy = camY, cz = camZ;
                if (!isOpaque(w, floor(cx), floor(cy), floor(cz))) {
                    updateFlood(w, secs, cx, cy, cz, velX, velY, velZ);
                } else if (flood != null && camInSolid) {
                    flood = null; // inside a block: the fill (made from open air) doesn't apply
                    mapVersion.incrementAndGet();
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                Simplify.LOG.debug("Flood fill failed", t);
            }
        }
    }

    private synchronized void ensureMapThread() {
        if (floodThread == null || !floodThread.isAlive()) {
            floodThread = new Thread(this::floodLoop, "Simplify Flood Fill");
            floodThread.setDaemon(true);
            floodThread.setPriority(Thread.MIN_PRIORITY);
            floodThread.start();
        }
        if (mapThread != null && mapThread.isAlive()) {
            return;
        }
        mapThread = new Thread(this::mapLoop, "Simplify Occluder Map");
        mapThread.setDaemon(true);
        mapThread.setPriority(Thread.MIN_PRIORITY);
        mapThread.start();
    }

    private void mapLoop() {
        double lx = Double.NaN, ly = 0, lz = 0;
        KeyedTargets lastSecs = null;
        int lastStamp = -1, made = 0;
        long secondStart = System.nanoTime();
        float lastMs = 10;
        while (true) {
            try {
                Thread.sleep(1);
                long nowN = System.nanoTime();
                if (nowN - secondStart >= 1_000_000_000L) {
                    mapsPerSecond = made;
                    made = 0;
                    secondStart = nowN;
                }
                WorldClient w = world;
                SimplifyConfig.Occlusion oc = SimplifyConfig.OCCLUSION;
                KeyedTargets secs = sections;
                if (w == null || !camValid || !SimplifyConfig.enabled || !oc.enabled || !oc.cullTerrain || secs == null) {
                    map = null;
                    prevMap = null;
                    Thread.sleep(50);
                    continue;
                }
                double cx = camX, cy = camY, cz = camZ;
                double vx = velX, vy = velY, vz = velZ;
                if (!oc.occluderMap) {
                    map = null;
                    prevMap = null;
                    Thread.sleep(5);
                    continue;
                }
                int st = mapStamp.get();
                double spd = Math.sqrt(vx * vx + vy * vy + vz * vz);
                if (spd < 0.05 && secs == lastSecs && st == lastStamp && Math.abs(cx - lx) < 0.01 && Math.abs(cy - ly) < 0.01 && Math.abs(cz - lz) < 0.01) {
                    Thread.sleep(10); // nothing changed
                    continue;
                }
                // aim where the camera will be about when this map gets used
                double lead = spd < 0.05 ? 0 : Math.min(0.12, lastMs / 1000.0 + 0.01);
                double dy = vy * lead;
                if (groundBound) {
                    dy = Math.max(-1.0, Math.min(1.0, dy));
                }
                double px = cx + vx * lead, py = cy + dy, pz = cz + vz * lead;
                if (OpacityCache.isOpaque(w, floor(px), floor(py), floor(pz))) {
                    px = cx;
                    py = cy;
                    pz = cz;
                }
                double range = Math.min(oc.occluderRange, oc.terrainRangeBlocks());
                OccluderMap.Result r = occMap.compute(w, px, py, pz, range, oc.strictCulling ? 0 : oc.occluderShrink, secs, st);
                lx = cx;
                ly = cy;
                lz = cz;
                lastSecs = secs;
                lastStamp = st;
                if (r == null) {
                    mapNulls++;
                    if (map != null && camInSolid) {
                        map = null; // inside a block: a map made from open air doesn't apply
                        prevMap = null;
                        mapVersion.incrementAndGet();
                    }
                }
                if (r != null) {
                    lastMs = r.ms;
                    prevMap = map;
                    map = r;
                    made++;
                    mapVersion.incrementAndGet(); // the main thread re-checks its lists
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                mapFailures++;
                if (mapFailures <= 3) {
                    Simplify.LOG.warn("Occluder map failed", t);
                }
            }
        }
    }

    /** 0 = the flood says hidden, 1 = possibly visible, -1 = no flood answer for this camera / section. */
    private int floodState(long key) {
        VisibilityFlood.Result f = flood;
        if (f == null || !SimplifyConfig.OCCLUSION.floodFill || floodMadeAt != floodStamp.get()) {
            return -1;
        }
        if (!f.covers(floor(camX), floor(camY), floor(camZ))) {
            return -1;
        }
        return f.state((int) TerrainCuller.centerX(key) >> 4, (int) TerrainCuller.centerY(key) >> 4, (int) TerrainCuller.centerZ(key) >> 4, key);
    }

    public boolean isSectionHidden(long key, double mx, double my, double mz) {
        if (!camValid) {
            return false;
        }
        if (FogTracker.fogged(key, camX, camY, camZ)) {
            return true; // completely inside the fog (underwater, lava, blindness): not one pixel would differ
        }
        if (frozen && outsideFrozenView(key)) {
            return true; // debug freeze: draw only what the frozen camera would have on screen
        }
        int fs = floodState(key);
        if (fs == 0) {
            return true; // nothing in it can be seen from anywhere the camera can be right now
        }
        if (mapHides(key, camX, camY, camZ)) {
            return true; // proven hidden by the occluder map, and the camera is within the drift it allows
        }
        // Standing still: one set lookup (the culling thread already did the distance checks, with a margin).
        SkipSet ss = skipSet;
        if (ss != null && ss.version == sectionResultVersion && Math.abs(camX - ss.x) < 0.02 && Math.abs(camY - ss.y) < 0.02
                && Math.abs(camZ - ss.z) < 0.02) {
            if (ss.keys.contains(key)) {
                return true;
            }
            SectionResult vr = hiddenSnapshot.get(key);
            return vr != null && !vr.hidden && viewHiddenValid(vr, mx, my, mz);
        }
        SectionResult r = hiddenSnapshot.get(key);
        if (r == null) {
            return false;
        }
        if (!r.hidden) {
            return viewHiddenValid(r, mx, my, mz); // seen only from outside the screen
        }
        if (SimplifyConfig.OCCLUSION.strictCulling && r.hidden) {
            return true; // strict: stays hidden until it is tested again, no showing it "just in case" while you move
        }
        return driftOk(r, mx, my, mz);
    }

    // ------------------------------------------------------------------ view: what's on screen

    public static final double VIEW_MARGIN_DEG = 12;
    private volatile double viewX, viewY, viewZ = 1;
    private volatile float viewFov = 70, viewAspect = 16f / 9f;
    private volatile boolean viewSet;

    /** This frame's view direction and field of view (main thread). */
    public void setView(double lx, double ly, double lz, float fovDeg, float aspect) {
        viewX = lx;
        viewY = ly;
        viewZ = lz;
        viewFov = fovDeg;
        viewAspect = aspect;
        viewSet = true;
    }

    /** {lx,ly,lz, fovDeg, aspect} of the camera culling works for (the frozen one when frozen). */
    double[] currentView() {
        if (frozen) {
            return new double[]{frozenLookX, frozenLookY, frozenLookZ, frozenFov, frozenAspect};
        }
        return new double[]{viewX, viewY, viewZ, viewFov, viewAspect};
    }

    /** Directions within the view, widened by a margin (so small turns don't matter). */
    static final class ViewCone {
        final double fx, fy, fz, rx, rz, ux, uy, uz, maxH, maxV;

        ViewCone(double[] v, double marginDeg) {
            double l = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
            fx = v[0] / l;
            fy = v[1] / l;
            fz = v[2] / l;
            double ax = -fz, az = fx, al = Math.sqrt(ax * ax + az * az);
            if (al < 1e-4) {
                ax = 1;
                az = 0;
                al = 1;
            }
            rx = ax / al;
            rz = az / al;
            ux = -rz * fy;
            uy = rz * fx - rx * fz;
            uz = rx * fy;
            double tv = Math.tan(Math.toRadians(v[3]) / 2);
            maxV = Math.atan(tv) + Math.toRadians(marginDeg);
            maxH = Math.atan(tv * v[4]) + Math.toRadians(marginDeg);
        }

        /** Could any part of a ball of radius pad around (dx,dy,dz) (relative to the camera) be on screen? */
        boolean contains(double dx, double dy, double dz, double pad) {
            double f = dx * fx + dy * fy + dz * fz, r = dx * rx + dz * rz, u = dx * ux + dy * uy + dz * uz;
            double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (d <= pad + 0.5) {
                return true;
            }
            double extra = Math.asin(Math.min(1, pad / d));
            return Math.abs(Math.atan2(r, f)) <= maxH + extra && Math.abs(Math.atan2(u, f)) <= maxV + extra;
        }
    }

    private final ThreadLocal<ViewCone[]> viewFilter = ThreadLocal.withInitial(() -> new ViewCone[1]);

    /** A view-hidden result still holds: camera hasn't moved/turned too far, and the view isn't wider. */
    private boolean viewHiddenValid(SectionResult r, double mx, double my, double mz) {
        if (!r.viewHidden || !SimplifyConfig.OCCLUSION.viewCulling) {
            return false;
        }
        double[] v = currentView();
        double l = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        double dot = (v[0] * r.vlx + v[1] * r.vly + v[2] * r.vlz) / l;
        if (dot < Math.cos(Math.toRadians(VIEW_MARGIN_DEG * 0.5))) {
            return false; // turned too far since: maybe on screen now
        }
        double dx = mx - camX, dy = my - camY, dz = mz - camZ;
        return r.distanceTo(camX, camY, camZ) <= tolerance(r, Math.sqrt(dx * dx + dy * dy + dz * dz));
    }

    // ------------------------------------------------------------------ debug inspector

    public static final int ST_VISIBLE = 0, ST_STALE = 1, ST_UNTESTED = 2, ST_HIDDEN_DRIFTED = 3, ST_NOCAM = 4,
            ST_FOG = 10, ST_FLOOD = 11, ST_MAP = 12, ST_RAYS = 13, ST_OUTSIDE = 14, ST_VIEW = 15;

    public static boolean isCulledStatus(int st) {
        return st >= 10;
    }

    /**
     * Why a section is drawn or not, mirroring {@link #isSectionHidden}. Fills {@code why} (if not null) with the
     * details: when/where it was last tested, how far the camera has moved since and how far it may.
     */
    public int explain(long key, StringBuilder why) {
        double cx = camX, cy = camY, cz = camZ;
        double mx = TerrainCuller.centerX(key), my = TerrainCuller.centerY(key), mz = TerrainCuller.centerZ(key);
        double dx = mx - cx, dy = my - cy, dz = mz - cz;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (why != null) {
            why.append(String.format("section %d %d %d, %.0f blocks away", (int) mx >> 4, (int) my >> 4, (int) mz >> 4, dist));
        }
        if (!camValid) {
            if (why != null) {
                why.append(" | no culling camera yet");
            }
            return ST_NOCAM;
        }
        if (FogTracker.fogged(key, cx, cy, cz)) {
            if (why != null) {
                why.append(String.format(" | inside the fog (fog solid past %.0f)", FogTracker.terrainCutoff));
            }
            return ST_FOG;
        }
        if (frozen && outsideFrozenView(key)) {
            if (why != null) {
                why.append(" | outside the frozen camera's view");
            }
            return ST_OUTSIDE;
        }
        int fs = floodState(key);
        if (why != null) {
            why.append(fs == 0 ? " | flood fill: unreachable" : fs == 1 ? " | flood fill: reachable" : " | flood fill: not covered");
        }
        if (fs == 0) {
            return ST_FLOOD;
        }
        OccluderMap.Result m = map;
        boolean mh = mapHides(key, cx, cy, cz);
        if (why != null) {
            why.append(m == null ? " | map: none" : mh ? " | map: hidden" : m.hidden.containsKey(key) ? " | map: hidden but camera moved too far" : " | map: not proven hidden");
        }
        if (mh) {
            return ST_MAP;
        }
        SectionResult r = sectionResults.get(key);
        if (r == null) {
            if (why != null) {
                KeyedTargets secs = sections;
                why.append(secs == null ? " | rays: never tested (culling has no section list!)" : " | rays: never tested ("
                        + secs.size + " sections in the culling list)");
            }
            return ST_UNTESTED;
        }
        double drift = r.distanceTo(cx, cy, cz);
        double tol = tolerance(r, dist);
        if (why != null) {
            why.append(String.format(" | rays: %s %.1fs ago, camera moved %.1f since (allowed %.1f)%s",
                    r.hidden ? "HIDDEN" : "visible", (System.nanoTime() - r.nanos) / 1e9, drift, tol, r.deep ? ", buried" : ""));
            if (!r.hidden) {
                switch (r.witness) {
                    case 0:
                        why.append(String.format(" | seen via a clear line to %.1f %.1f %.1f", r.wx, r.wy, r.wz));
                        break;
                    case 1:
                        why.append(" | always drawn: right next to the camera");
                        break;
                    case 2:
                        why.append(" | beyond the culling range");
                        break;
                    case 3:
                        why.append(" | counted visible: a predicted camera point was inside a block");
                        break;
                    default:
                        break;
                }
            }
        }
        if (r.hidden) {
            return isSectionHidden(key, mx, my, mz) ? ST_RAYS : ST_HIDDEN_DRIFTED;
        }
        if (r.viewHidden) {
            if (why != null) {
                why.append(viewHiddenValid(r, mx, my, mz) ? " | only visible from outside the screen" : " | was off-screen-only, but you turned/moved");
            }
            if (viewHiddenValid(r, mx, my, mz)) {
                return ST_VIEW;
            }
        }
        return drift <= tol ? ST_VISIBLE : ST_STALE;
    }

    /** Exact test from the camera's current point (debug, any thread): true if provably hidden. */
    public boolean exactHidden(WorldClient w, long key) {
        double cx = camX, cy = camY, cz = camZ;
        double mx = TerrainCuller.centerX(key), my = TerrainCuller.centerY(key), mz = TerrainCuller.centerZ(key);
        double[] b = {mx - 8, my - 8, mz - 8, mx + 8, my + 8, mz + 8};
        int[] depth = depthState.get();
        depth[0] = 0;
        depth[1] = 0;
        depth[2] = 0;
        tolState.get()[0] = Double.MAX_VALUE;
        return !isSectionVisible(w, cx, cy, cz, b, 0);
    }

    /** Visible result's witness point {x,y,z,kind} (kind 0 = a clear line of sight reached it), or null. */
    public float[] witness(long key) {
        SectionResult r = sectionResults.get(key);
        if (r == null || r.hidden || r.witness < 0) {
            return null;
        }
        return new float[]{r.wx, r.wy, r.wz, r.witness};
    }

    public boolean cameraInSolid() {
        return camInSolid;
    }

    /** Last test said hidden (whether or not the camera has moved away since). */
    public boolean hasHiddenResult(long key) {
        return floodState(key) != 0 && !mapHides(key, camX, camY, camZ) && hiddenSnapshot.containsKey(key);
    }

    private boolean driftOk(SectionResult r, double mx, double my, double mz) {
        double cx = camX, cy = camY, cz = camZ;
        double dx = mx - cx, dy = my - cy, dz = mz - cz;
        return r.distanceTo(cx, cy, cz) <= tolerance(r, Math.sqrt(dx * dx + dy * dy + dz * dz));
    }

    /**
     * How far the camera may be from a result's tested path. Ordinary results: a block or so (more when far away).
     * Buried results: a fraction of the distance. Moving the camera by s shifts a line of sight by only s*k/d at k
     * blocks from a section d blocks away, so a seal of several blocks right around the section can't open up.
     */
    private static double baseTolerance(double dist) {
        SimplifyConfig.Occlusion oc = SimplifyConfig.OCCLUSION;
        return oc.maxCameraDrift * Math.max(1.0, dist / 32.0);
    }

    private static double tolerance(SectionResult r, double dist) {
        if (!r.hidden) {
            // visible stays visible (safe): this only decides when to look again. Strict: look again after a few
            // blocks at most, so things that went out of sight while you move get culled soon.
            double t = baseTolerance(dist);
            return SimplifyConfig.OCCLUSION.strictCulling ? Math.min(t, 4.0) : t;
        }
        // Hidden: as far as the measured parallax allows (a cave sealed near itself: far; something behind a wall
        // right in front of you: a fraction of a block).
        SimplifyConfig.Occlusion oc = SimplifyConfig.OCCLUSION;
        return Math.max(oc.minHiddenTolerance, Math.min(r.parallax, Math.max(8.0, dist * 0.5)));
    }
    /** Sections tested since start (for tests per second). */
    public volatile long totalTested;

    public int sectionsBuriedKnown() {
        return sectionsBuriedKnown;
    }

    // ------------------------------------------------------------------ publishing (client/render thread)

    public void publishParticleCells(KeyedTargets t) {
        particleCells = t;
    }

    public boolean hasSections() {
        return sections != null;
    }

    public void publishSections(KeyedTargets t) {
        sections = t;
        if (t == null) {
            sectionResults.clear();
        hiddenSnapshot = new Long2ObjectOpenHashMap<>();
            sectionResultVersion++;
        }
    }

    /** Client thread, once per tick. */
    public void publishSnapshot(Minecraft mc) {
        WorldClient w = mc.world;
        Entity view = mc.getRenderViewEntity();
        if (w == null || view == null) {
            clear();
            return;
        }
        if (w != world) {
            // new dimension / world: drop results that belong to the old one
            particleResult = null;
            sectionResults.clear();
        hiddenSnapshot = new Long2ObjectOpenHashMap<>();
        }
        world = w;
        ensureThread();

        SimplifyConfig.Occlusion cfg = SimplifyConfig.OCCLUSION;
        double range = cfg.range;
        double r2 = range * range;
        double cx = camValid ? camX : view.posX, cy = camValid ? camY : view.posY, cz = camValid ? camZ : view.posZ;

        List<Entity> entities = w.loadedEntityList;
        List<TileEntity> tiles = w.loadedTileEntityList;
        int cap = (cfg.cullEntities ? entities.size() : 0) + (cfg.cullTileEntities ? tiles.size() : 0);
        if (scratchTargets.length < cap) {
            scratchTargets = new Cullable[cap + cap / 4];
            scratchBoxes = new double[scratchTargets.length * 6];
        }
        Cullable[] targets = scratchTargets;
        double[] boxes = scratchBoxes;
        int n = 0;
        SimplifyConfig.Entities ecfg = SimplifyConfig.ENTITIES;

        if (cfg.cullEntities) {
            for (int i = 0, s = entities.size(); i < s && n < cap; i++) {
                Entity e = entities.get(i);
                if (e == view) {
                    continue;
                }
                double dx = e.posX - cx, dy = e.posY - cy, dz = e.posZ - cz;
                double d2 = dx * dx + dy * dy + dz * dz;
                if (d2 > r2) {
                    continue;
                }
                // items / XP beyond their render distance are culled by distance anyway: don't test them
                if (ecfg.distanceCulling) {
                    double max = e instanceof net.minecraft.entity.item.EntityItem ? ecfg.itemMaxDistance
                            : e instanceof net.minecraft.entity.item.EntityXPOrb ? ecfg.xpOrbMaxDistance : 0;
                    if (max > 0 && d2 > max * max) {
                        continue;
                    }
                }
                AxisAlignedBB bb = e.getRenderBoundingBox();
                if (EntityCuller.isInfinite(bb)) {
                    continue;
                }
                // Grow by recent motion: the result can be up to ~2 ticks old by the time it's used.
                double pad = cfg.entityPadding;
                double gx = Math.abs(e.motionX) * 3 + pad;
                double gy = Math.abs(e.motionY) * 3 + pad;
                double gz = Math.abs(e.motionZ) * 3 + pad;
                int o = n * 6;
                boxes[o] = bb.minX - gx;
                boxes[o + 1] = bb.minY - gy;
                boxes[o + 2] = bb.minZ - gz;
                boxes[o + 3] = bb.maxX + gx;
                boxes[o + 4] = bb.maxY + gy;
                boxes[o + 5] = bb.maxZ + gz;
                targets[n++] = (Cullable) e;
            }
        }

        if (cfg.cullTileEntities) {
            TileEntityRendererDispatcher dispatcher = TileEntityRendererDispatcher.instance;
            for (int i = 0, s = tiles.size(); i < s && n < cap; i++) {
                TileEntity te = tiles.get(i);
                if (te.isInvalid() || dispatcher.getRenderer(te) == null || ClassFilter.isTileExempt(te.getClass())) {
                    continue;
                }
                double d = te.getDistanceSq(cx, cy, cz);
                if (d > r2) {
                    continue;
                }
                AxisAlignedBB bb = te.getRenderBoundingBox();
                if (bb == TileEntity.INFINITE_EXTENT_AABB || EntityCuller.isInfinite(bb)) {
                    continue;
                }
                int o = n * 6;
                boxes[o] = bb.minX;
                boxes[o + 1] = bb.minY;
                boxes[o + 2] = bb.minZ;
                boxes[o + 3] = bb.maxX;
                boxes[o + 4] = bb.maxY;
                boxes[o + 5] = bb.maxZ;
                targets[n++] = (Cullable) te;
            }
        }

        // exact-size copies for the culling thread (the scratch arrays are reused next tick)
        snapshot = new Snapshot(java.util.Arrays.copyOf(targets, n), java.util.Arrays.copyOf(boxes, n * 6), n);
        java.util.Arrays.fill(targets, 0, n, null); // don't keep entities alive
    }

    private Cullable[] scratchTargets = new Cullable[0];
    private double[] scratchBoxes = new double[0];

    private synchronized void ensureThread() {
        ensureMapThread();
        if (thread != null && thread.isAlive()) {
            return;
        }
        thread = new Thread(this, "Simplify Occlusion Culler");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY); // never ahead of rendering, the server or chunk building
        thread.start();
    }

    // ------------------------------------------------------------------ the culling thread

    @Override
    public void run() {
        while (true) {
            try {
                Thread.sleep(Math.max(1, SimplifyConfig.OCCLUSION.passIntervalMs));
                WorldClient w = world;
                if (w == null || !camValid || !SimplifyConfig.enabled || !SimplifyConfig.OCCLUSION.enabled) {
                    continue;
                }
                long t0 = System.nanoTime();
                pass(w, camX, camY, camZ);
                lastPassMs = (System.nanoTime() - t0) / 1_000_000f;
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                // World data can change under us; a failed pass just means no culling for a moment.
                Simplify.LOG.debug("Occlusion pass failed", t);
            }
        }
    }

    private Snapshot lastObjSnap;
    private double objCamX = Double.NaN, objCamY, objCamZ;

    private void pass(WorldClient w, double cx, double cy, double cz) {
        OpacityCache.tick();
        passId++;
        resetCacheIfNewPass();
        SimplifyConfig.Occlusion cfg = SimplifyConfig.OCCLUSION;
        long now = System.nanoTime();
        // Inside a block only counts once the camera has stayed there a moment (spectator, noclip). A camera that
        // dips into a block for a frame or two (stepping up, jumping under an overhang) keeps everything as it was:
        // it used to throw away every result, the map and the fill, and draw everything until re-tested.
        boolean rawInside = isOpaque(w, floor(cx), floor(cy), floor(cz));
        if (!rawInside) {
            solidSince = 0;
        } else if (solidSince == 0) {
            solidSince = now;
        }
        boolean camInsideOpaque = rawInside && now - solidSince > 500_000_000L;
        camInSolid = camInsideOpaque;

        // --- entities and block entities
        Snapshot snap = snapshot;
        int hiddenObjects = lastObjectsHidden;
        // Entities only move once per game tick (a new snapshot): re-test on a new snapshot or a camera move only,
        // not every pass.
        double ex = cx - objCamX, ey = cy - objCamY, ez = cz - objCamZ;
        boolean objWork = snap != lastObjSnap || ex * ex + ey * ey + ez * ez > 0.01;
        if (snap != null && objWork) {
            lastObjSnap = snap;
            objCamX = cx;
            objCamY = cy;
            objCamZ = cz;
            hiddenObjects = 0;
            for (int i = 0; i < snap.size; i++) {
                Cullable target = snap.targets[i];
                boolean visible = isObjectVisible(w, cx, cy, cz, snap.boxes, i * 6, cfg.range);
                target.simplify$setOcclusionResult(!visible, now);
                if (!visible) {
                    hiddenObjects++;
                }
            }
            lastObjects = snap.size;
        } else if (snap == null) {
            lastObjects = 0;
            hiddenObjects = 0;
        }
        lastObjectsHidden = hiddenObjects;

        // --- particle cells
        KeyedTargets cells = particleCells;
        if (cells != null && cfg.cullParticles) {
            LongOpenHashSet hidden = new LongOpenHashSet();
            {
                for (int i = 0; i < cells.size; i++) {
                    if (!isObjectVisible(w, cx, cy, cz, cells.boxes, i * 6, cfg.range)) {
                        hidden.add(cells.keys[i]);
                    }
                }
            }
            particleResult = new KeyedResult(hidden, cx, cy, cz, cells.size);
        } else {
            particleResult = null;
        }

        // --- terrain sections (time-budgeted, multi-threaded, incremental)
        camInsideOpaqueNow = camInsideOpaque;
        KeyedTargets secs = sections;
        if (camInsideOpaque != lastPassInSolid) {
            lastPassInSolid = camInsideOpaque;
            sectionResults.clear(); // results from inside a block and from open air mean different things
            hiddenSnapshot = new Long2ObjectOpenHashMap<>();
            skipSet = null;
            sectionResultVersion++;
        }
        if (secs != null && cfg.cullTerrain && !(rawInside && !camInsideOpaque)) {
            terrainPass(w, secs, cx, cy, cz); // (not while the camera just dipped into a block: lines from there are wrong)
        }
    }

    /**
     * Re-test the sections that need it most, nearest first, within a time budget, on several threads:
     * never tested, then ones the camera moved away from (relative to their distance), then ones older than 2 s.
     */
    private void terrainPass(final WorldClient w, final KeyedTargets secs, final double cx, final double cy, final double cz) {
        long t0 = System.nanoTime();
        int n = secs.size;
        LongOpenHashSet view = inViewSet();

        // Test from several points along the predicted path, so results stay valid while moving in a straight line.
        // Spacing <= 1.5 blocks near you; the length follows your speed and render distance (predictBlocks()).
        double vx = velX, vy = velY, vz = velZ;
        double spd = Math.sqrt(vx * vx + vy * vy + vz * vz);
        SimplifyConfig.Occlusion oc = SimplifyConfig.OCCLUSION;
        // Dense part: the first DENSE blocks, every <= 1.5 blocks, for every section.
        // Sparse part: the rest, out to predictBlocks(), only for buried sections (spacing grows with their distance).
        // On foot you can't keep rising or falling (jumps, steps): limit the vertical part of the prediction.
        double px = vx * oc.predictAheadSeconds, py = vy * oc.predictAheadSeconds, pz = vz * oc.predictAheadSeconds;
        if (groundBound) {
            py = Math.max(-1.5, Math.min(1.3, py));
        }
        double plen = Math.sqrt(px * px + py * py + pz * pz);
        final double ux = plen > 1e-6 ? px / plen : 0, uy = plen > 1e-6 ? py / plen : 0, uz = plen > 1e-6 ? pz / plen : 0;
        // The camera can't go through solid blocks: stop the path in front of the first one (landing, walls).
        // Strict: test from where the camera is, not from a whole predicted path (a section hidden from here is hidden now;
        // hidden ones are re-tested as you move and stay hidden meanwhile).
        double pl = spd < 0.5 || oc.strictCulling ? 0 : Math.min(plen, oc.predictBlocks());
        for (double a = 0.5; a <= pl; a += 0.5) {
            if (isOpaque(w, floor(cx + ux * a), floor(cy + uy * a), floor(cz + uz * a))) {
                pl = Math.max(0, a - 0.75);
                break;
            }
        }
        final double pathLen = pl;
        final double denseLen = Math.min(pathLen, DENSE);

        final int origins = pathLen < 0.5 ? 1 : Math.min(17, (int) Math.ceil(denseLen / 1.5) + 1);
        final double ex = cx + ux * denseLen, ey = cy + uy * denseLen, ez = cz + uz * denseLen;
        final int buried = oc.buriedDepth;
        final double ratio = oc.buriedDriftRatio;
        lastOrigins = origins;
        // World changes: mark sections whose lines of sight pass near a changed block.
        double[] ch;
        int nChanges = 0;
        java.util.ArrayList<double[]> changes = null;
        while ((ch = worldChanges.poll()) != null) {
            if (ch[3] < 0 || ++nChanges > 256) {
                allDirty = true;
                worldChanges.clear();
                break;
            }
            if (changes == null) {
                changes = new java.util.ArrayList<>();
            }
            changes.add(ch);
        }
        if (allDirty) {
            for (int i = 0; i < n; i++) {
                dirty.add(secs.keys[i]);
            }
            allDirty = false;
        } else if (changes != null) {
            for (int i = 0; i < n; i++) {
                int o = i * 6;
                double sx = (secs.boxes[o] + secs.boxes[o + 3]) * 0.5 - cx, sy = (secs.boxes[o + 1] + secs.boxes[o + 4]) * 0.5 - cy,
                        sz = (secs.boxes[o + 2] + secs.boxes[o + 5]) * 0.5 - cz;
                double len2 = sx * sx + sy * sy + sz * sz;
                for (double[] c : changes) {
                    // distance from the change to the camera->section line, against the cone of sight lines to it
                    double wx = c[0] - cx, wy = c[1] - cy, wz = c[2] - cz;
                    double f = len2 > 1e-9 ? (wx * sx + wy * sy + wz * sz) / len2 : 0;
                    f = f < 0 ? 0 : (f > 1 ? 1 : f);
                    double qx = wx - sx * f, qy = wy - sy * f, qz = wz - sz * f;
                    double reach = c[3] + 2.0 + 14.0 * f;
                    if (qx * qx + qy * qy + qz * qz <= reach * reach) {
                        dirty.add(secs.keys[i]);
                        break;
                    }
                }
            }
        }

        // Nothing changed at all since the last scan (camera, sections, view, world) and nothing left to do: idle.
        long nowMs = t0 / 1_000_000L;
        boolean safety = nowMs - lastSafetyScan > 20_000; // rare safety refresh of in-view results
        double mdx = cx - scanX, mdy = cy - scanY, mdz = cz - scanZ;
        // (the last scan must also have been made at rest: results tested along a path need one more look once stopped)
        if (!backlog && !safety && changes == null && secs == scannedSecs && view == scannedView && spd < 0.05
                && scannedAtRest && skipSetFresh && mdx * mdx + mdy * mdy + mdz * mdz < 1e-4) { // 0.01 block: below any tolerance
            lastTerrainTested = 0;
            lastTerrainQueued = 0;
            lastTerrainMs = (System.nanoTime() - t0) / 1_000_000f;
            return;
        }
        if (safety) {
            lastSafetyScan = nowMs;
        }
        scannedSecs = secs;
        scannedView = view;
        scannedAtRest = pathLen < 0.5;
        scanX = cx;
        scanY = cy;
        scanZ = cz;

        if (orderBuf.length < n) {
            orderBuf = new long[n + n / 4];
        }
        long[] order = orderBuf;
        int queued = 0;
        // at rest: also collect what is hidden right here, for the main thread's fast path
        final boolean atRest = pathLen < 0.5 && spd < 0.05;
        // the view (for "only visible from off screen"), fixed for this pass
        final double[] viewLook;
        final ViewCone viewCone;
        {
            double[] v = currentView();
            double l = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
            viewLook = new double[]{v[0] / l, v[1] / l, v[2] / l};
            viewCone = SimplifyConfig.OCCLUSION.viewCulling && (viewSet || frozen) && SimplifyConfig.OCCLUSION.strictCulling ? new ViewCone(v, VIEW_MARGIN_DEG) : null;
        }
        final double turnCos = Math.cos(Math.toRadians(VIEW_MARGIN_DEG * 0.5));
        LongOpenHashSet restSkip = atRest ? new LongOpenHashSet(Math.max(16, sectionsHiddenKnown)) : null;
        skipSet = null;
        skipSetFresh = false;
        int hiddenKnown = 0, buriedKnown = 0;
        for (int i = 0; i < n; i++) {
            long key = secs.keys[i];
            int o = i * 6;
            if (floodState(key) == 0 || mapHides(key, cx, cy, cz)) {
                continue; // the flood fill / occluder map already knows it's hidden: no rays needed
            }
            double mx = (secs.boxes[o] + secs.boxes[o + 3]) * 0.5, my = (secs.boxes[o + 1] + secs.boxes[o + 4]) * 0.5,
                    mz = (secs.boxes[o + 2] + secs.boxes[o + 5]) * 0.5;
            double ddx = mx - cx, ddy = my - cy, ddz = mz - cz;
            double dist = Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz);
            SectionResult r = sectionResults.get(key);
            boolean inView = view.contains(key);
            int urgency;
            if (r == null) {
                urgency = inView ? 0 : 3;
            } else {
                if (r.hidden) {
                    hiddenKnown++;
                    if (r.deep) {
                        buriedKnown++;
                    }
                }
                double drift = r.distanceTo(cx, cy, cz);
                double tol = tolerance(r, dist);
                if (restSkip != null && r.hidden && drift <= tol - 0.05 && !dirty.contains(key)) {
                    restSkip.add(key);
                }
                // A visible result tested along a path while moving: once stopped, test again from here
                // (it may have been visible only from further along, e.g. the top of a jump).
                boolean pathGone = !r.hidden && pathLen < 0.5 && r.segmentLength() > 1.0;
                boolean changed = dirty.contains(key);
                // visible results checked against the view: turned more than half the margin since -> look again
                if (!r.hidden && viewCone != null && r.witness >= 0
                        && viewLook[0] * r.vlx + viewLook[1] * r.vly + viewLook[2] * r.vlz < turnCos) {
                    changed = true;
                }
                if (r.hidden && (drift > tol * 0.5 || changed)) {
                    urgency = inView ? 1 : 4;
                } else if (drift > tol * 0.5 || pathGone || changed) {
                    urgency = inView ? 2 : 5;
                } else if (safety && inView && t0 - r.nanos > 20_000_000_000L) {
                    urgency = 6;
                } else {
                    continue; // still good
                }
            }
            // sort key: urgency, then distance (0.25-block buckets), then index
            long d = Math.min((long) (dist * 4), 0xFFFFFL);
            order[queued++] = ((long) urgency << 52) | (d << 24) | i;
        }
        // drop results of sections that are gone
        if (sectionResults.size() > n + 1024) {
            LongOpenHashSet live = new LongOpenHashSet(n);
            for (int i = 0; i < n; i++) {
                live.add(secs.keys[i]);
            }
            sectionResults.keySet().removeIf(k -> !live.contains((long) k));
            dirty.retainAll(live);
        }
        java.util.Arrays.sort(order, 0, queued);
        sectionsKnown = n;
        sectionsHiddenKnown = hiddenKnown;
        sectionsBuriedKnown = buriedKnown;
        lastTerrainQueued = queued;

        final long deadline = t0 + SimplifyConfig.OCCLUSION.terrainBudgetMs * 1_000_000L;
        final long[] work = order;
        final int total = queued;
        final java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger tested = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean changed = new java.util.concurrent.atomic.AtomicBoolean();
        final long[] testedKeys = new long[total];
        java.util.Arrays.fill(testedKeys, Long.MIN_VALUE);
        final long now = t0;

        Runnable task = () -> {
            resetCacheIfNewPass();
            int k;
            while ((k = next.getAndIncrement()) < total && System.nanoTime() < deadline) {
                int i = (int) (work[k] & 0xFFFFFF);
                int[] depth = depthState.get();
                depth[0] = buried;
                depth[1] = 0;
                depth[2] = 1;
                double[] tolS = tolState.get();
                tolS[0] = Double.MAX_VALUE;
                boolean visible = false;
                witnessState.get()[3] = 3; // (stays 3 if it counted as visible because a predicted point was inside rock)
                int o6 = i * 6;
                double qx = (secs.boxes[o6] + secs.boxes[o6 + 3]) * 0.5 - cx, qy = (secs.boxes[o6 + 1] + secs.boxes[o6 + 4]) * 0.5 - cy,
                        qz = (secs.boxes[o6 + 2] + secs.boxes[o6 + 5]) * 0.5 - cz;
                double secDist = Math.sqrt(qx * qx + qy * qy + qz * qz);
                // Points every <= 2 x the drift this section tolerates anyway: far sections need far fewer.
                double spacing = Math.max(1.5, 2 * baseTolerance(secDist));
                int myOrigins = origins == 1 ? 1 : Math.min(origins, (int) Math.ceil(denseLen / spacing) + 1);
                for (int p = 0; p < myOrigins && !visible; p++) {
                    double f = myOrigins == 1 ? 0 : p / (double) (myOrigins - 1);
                    double ox = cx + (ex - cx) * f, oy = cy + (ey - cy) * f, oz = cz + (ez - cz) * f;
                    visible = (p > 0 && isOpaque(w, floor(ox), floor(oy), floor(oz))) // a predicted point inside rock: be safe
                            || isSectionVisible(w, ox, oy, oz, secs.boxes, i * 6);
                }
                boolean deep = !visible && buried > 0 && depth[1] == 0;
                double rx = ex, ry = ey, rz = ez;
                if (deep && pathLen > denseLen + 0.5 && ratio > 0) {
                    // Buried: extend along the rest of the path. Spacing <= 2 x the drift a buried result tolerates
                    // at this distance, so every point between two tested ones is covered.
                    int o = i * 6;
                    double mx = (secs.boxes[o] + secs.boxes[o + 3]) * 0.5 - cx, my = (secs.boxes[o + 1] + secs.boxes[o + 4]) * 0.5 - cy,
                            mz = (secs.boxes[o + 2] + secs.boxes[o + 5]) * 0.5 - cz;
                    double step = Math.max(1.5, Math.sqrt(mx * mx + my * my + mz * mz) * ratio * 1.5);
                    double denseTol = tolS[0];
                    for (int n2 = 1; n2 <= 24; n2++) {
                        double along = Math.min(pathLen, denseLen + step * n2);
                        double ox = cx + ux * along, oy = cy + uy * along, oz = cz + uz * along;
                        depth[1] = 0;
                        if (isOpaque(w, floor(ox), floor(oy), floor(oz)) || isSectionVisible(w, ox, oy, oz, secs.boxes, i * 6)
                                || depth[1] != 0) {
                            tolS[0] = denseTol;
                            break;
                        }
                        denseTol = tolS[0];
                        rx = ox;
                        ry = oy;
                        rz = oz;
                        if (along >= pathLen) {
                            break;
                        }
                    }
                }
                depth[0] = 0;
                depth[2] = 0;
                SectionResult nr = new SectionResult(!visible, deep, (float) Math.min(tolS[0], 1e6), cx, cy, cz, origins == 1 && rx == ex ? cx : rx, origins == 1 && rx == ex ? cy : ry,
                                origins == 1 && rx == ex ? cz : rz, now);
                if (visible) {
                    double[] wt = witnessState.get();
                    nr.wx = (float) wt[0];
                    nr.wy = (float) wt[1];
                    nr.wz = (float) wt[2];
                    nr.witness = (byte) wt[3];
                    // Seen, but is the spot it's seen at on screen? If not, look again with only on-screen lines of
                    // sight: a section only visible through a window behind you isn't drawn.
                    if (viewCone != null && origins == 1 && wt[3] == 0 && !viewCone.contains(wt[0] - cx, wt[1] - cy, wt[2] - cz, 0.9)) {
                        ViewCone[] vf = viewFilter.get();
                        vf[0] = viewCone;
                        depth[0] = 0;
                        depth[2] = 0;
                        boolean onScreen;
                        try {
                            onScreen = isSectionVisible(w, cx, cy, cz, secs.boxes, i * 6);
                        } finally {
                            vf[0] = null;
                        }
                        if (onScreen) {
                            double[] w2 = witnessState.get();
                            nr.wx = (float) w2[0];
                            nr.wy = (float) w2[1];
                            nr.wz = (float) w2[2];
                            nr.witness = (byte) w2[3];
                        } else {
                            nr.viewHidden = true;
                        }
                    }
                    nr.vlx = (float) viewLook[0];
                    nr.vly = (float) viewLook[1];
                    nr.vlz = (float) viewLook[2];
                }
                SectionResult old = sectionResults.put(secs.keys[i], nr);
                if (old == null ? !visible || nr.viewHidden : old.hidden == visible || old.viewHidden != nr.viewHidden) {
                    changed.set(true);
                }
                tested.incrementAndGet();
                testedKeys[k] = secs.keys[i];
            }
        };

        int threads = terrainThreads();
        if (threads <= 1 || total < 32) {
            task.run();
            lastTerrainWorkers = 1;
        } else {
            java.util.concurrent.ExecutorService pool = pool(threads);
            java.util.List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
            for (int t = 0; t < threads; t++) {
                fs.add(pool.submit(task));
            }
            for (java.util.concurrent.Future<?> f : fs) {
                try {
                    f.get();
                } catch (Exception e) {
                    Simplify.LOG.debug("terrain worker failed", e);
                }
            }
            lastTerrainWorkers = threads;
        }
        if (changed.get()) {
            sectionResultVersion++;
        }
        publishHiddenSnapshot();
        if (restSkip != null && !changed.get() && tested.get() == total) {
            skipSet = new SkipSet(restSkip, cx, cy, cz, sectionResultVersion);
            skipSetFresh = true;
        }
        for (long k : testedKeys) {
            if (k != Long.MIN_VALUE) {
                dirty.remove(k);
            }
        }
        backlog = tested.get() < total;
        totalTested += tested.get();
        lastTerrainTested = tested.get();
        lastTerrainMs = (System.nanoTime() - t0) / 1_000_000f;
    }

    private int terrainThreads() {
        int cfg = SimplifyConfig.OCCLUSION.terrainThreads;
        if (cfg > 0) {
            return cfg;
        }
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(4, cores / 4));
    }

    private java.util.concurrent.ExecutorService pool(int threads) {
        if (workers == null || workerCount != threads) {
            if (workers != null) {
                workers.shutdown();
            }
            workerCount = threads;
            final java.util.concurrent.atomic.AtomicInteger id = new java.util.concurrent.atomic.AtomicInteger();
            workers = java.util.concurrent.Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "Simplify Terrain Culler #" + id.incrementAndGet());
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY); // never ahead of the game, server or chunk builders
                return t;
            });
        }
        return workers;
    }

    // ------------------------------------------------------------------ visibility tests

    /** Small/medium boxes: centre, 8 corners, and (for larger ones) face centres. */
    private boolean isObjectVisible(WorldClient w, double cx, double cy, double cz, double[] b, int o, double range) {
        double x0 = b[o], y0 = b[o + 1], z0 = b[o + 2], x1 = b[o + 3], y1 = b[o + 4], z1 = b[o + 5];
        if (cx >= x0 - 0.5 && cx <= x1 + 0.5 && cy >= y0 - 0.5 && cy <= y1 + 0.5 && cz >= z0 - 0.5 && cz <= z1 + 0.5) {
            return true;
        }
        double sx = x1 - x0, sy = y1 - y0, sz = z1 - z0;
        double maxSize = SimplifyConfig.OCCLUSION.maxObjectSize;
        if (sx > maxSize || sy > maxSize || sz > maxSize) {
            return true; // huge render boxes (multiblocks, bosses): not worth sampling
        }
        double mx = (x0 + x1) * 0.5, my = (y0 + y1) * 0.5, mz = (z0 + z1) * 0.5;
        double ddx = mx - cx, ddy = my - cy, ddz = mz - cz;
        if (ddx * ddx + ddy * ddy + ddz * ddz > range * range) {
            return true;
        }

        if (rayClear(w, cx, cy, cz, mx, my, mz)) {
            return true;
        }
        double ex = Math.min(0.05, sx * 0.25), ey = Math.min(0.05, sy * 0.25), ez = Math.min(0.05, sz * 0.25);
        double ax = x0 + ex, bx = x1 - ex, ay = y0 + ey, by = y1 - ey, az = z0 + ez, bz = z1 - ez;
        if (rayClear(w, cx, cy, cz, ax, ay, az) || rayClear(w, cx, cy, cz, bx, ay, az)
                || rayClear(w, cx, cy, cz, ax, by, az) || rayClear(w, cx, cy, cz, bx, by, az)
                || rayClear(w, cx, cy, cz, ax, ay, bz) || rayClear(w, cx, cy, cz, bx, ay, bz)
                || rayClear(w, cx, cy, cz, ax, by, bz) || rayClear(w, cx, cy, cz, bx, by, bz)) {
            return true;
        }
        if (SimplifyConfig.OCCLUSION.sampleFaceCenters && (sx > 1.5 || sy > 1.5 || sz > 1.5)) {
            return rayClear(w, cx, cy, cz, ax, my, mz) || rayClear(w, cx, cy, cz, bx, my, mz)
                    || rayClear(w, cx, cy, cz, mx, ay, mz) || rayClear(w, cx, cy, cz, mx, by, mz)
                    || rayClear(w, cx, cy, cz, mx, my, az) || rayClear(w, cx, cy, cz, mx, my, bz);
        }
        return false;
    }

    /**
     * Terrain sections, exact at block level.
     * <p>
     * Any line of sight to geometry inside the section's box must enter the box through one of its camera-facing
     * sides, and the block just outside that entry point is necessarily non-solid (the ray passed through it). So the
     * section can only be visible if some non-solid block in the one-block "shell" just outside its camera-facing
     * sides is visible from the camera. We test every such block (solid ones are skipped at once, which keeps buried
     * caves cheap). Unlike a sparse sample grid, a gap one block wide can't slip between the rays.
     * The box is grown by one block on every side as a safety margin.
     */
    private boolean isSectionVisible(WorldClient w, double cx, double cy, double cz, double[] b, int o) {
        SimplifyConfig.Occlusion cfg = SimplifyConfig.OCCLUSION;
        final int g = cfg.sectionMargin;
        int x0 = floor(b[o]) - g, y0 = floor(b[o + 1]) - g, z0 = floor(b[o + 2]) - g;
        int x1 = ceil(b[o + 3]) + g, y1 = ceil(b[o + 4]) + g, z1 = ceil(b[o + 5]) + g; // exclusive

        // Distance from camera to the box (0 if inside).
        double qx = Math.max(Math.max(x0 - cx, 0), cx - x1);
        double qy = Math.max(Math.max(y0 - cy, 0), cy - y1);
        double qz = Math.max(Math.max(z0 - cz, 0), cz - z1);
        double d2 = qx * qx + qy * qy + qz * qz;
        double min = cfg.terrainNearDistance;
        if (d2 < min * min || d2 > cfg.terrainRangeBlocks() * cfg.terrainRangeBlocks()) {
            double[] wt = witnessState.get();
            wt[0] = (b[o] + b[o + 3]) * 0.5;
            wt[1] = (b[o + 1] + b[o + 4]) * 0.5;
            wt[2] = (b[o + 2] + b[o + 5]) * 0.5;
            wt[3] = d2 < min * min ? 1 : 2;
            return true;
        }

        // Cheap first: a few rays at the air just outside each camera-facing side. Most visible sections stop here.
        // (no depth measuring here: these rays may end inside solid blocks; the exact shell test below covers every gap)
        int[] depth = depthState.get();
        int need = depth[0], rec = depth[2];
        depth[0] = 0;
        depth[2] = 0;
        boolean quick = quickFaces(w, cx, cy, cz, x0, y0, z0, x1, y1, z1);
        depth[0] = need;
        depth[2] = rec;
        if (quick) return true;

        // Exact: every non-solid block in the one-block shell outside the camera-facing sides.
        if (cx < x0 && shellX(w, cx, cy, cz, x0 - 1, y0, y1, z0, z1)) return true;
        if (cx >= x1 && shellX(w, cx, cy, cz, x1, y0, y1, z0, z1)) return true;
        if (cy < y0 && shellY(w, cx, cy, cz, y0 - 1, x0, x1, z0, z1)) return true;
        if (cy >= y1 && shellY(w, cx, cy, cz, y1, x0, x1, z0, z1)) return true;
        if (cz < z0 && shellZ(w, cx, cy, cz, z0 - 1, x0, x1, y0, y1)) return true;
        if (cz >= z1 && shellZ(w, cx, cy, cz, z1, x0, x1, y0, y1)) return true;
        return false;
    }

    private boolean quickFaces(WorldClient w, double cx, double cy, double cz, int x0, int y0, int z0, int x1, int y1, int z1) {
        // x0..x1 etc. are the grown block box (exclusive max); sample the shell layer at 3 x 3 points per side
        for (int a = 0; a < 3; a++) {
            for (int b = 0; b < 3; b++) {
                double fu = (a + 0.5) / 3.0, fv = (b + 0.5) / 3.0;
                double py = y0 + (y1 - y0) * fu, pz = z0 + (z1 - z0) * fv, px = x0 + (x1 - x0) * fu;
                double pz2 = z0 + (z1 - z0) * fv, py2 = y0 + (y1 - y0) * fv;
                ViewCone vc = viewFilter.get()[0];
                if (vc != null) {
                    // only lines of sight that are on screen count
                    if (cx < x0 && vc.contains(x0 - 0.5 - cx, py - cy, pz - cz, 0.9) && rayClear(w, cx, cy, cz, x0 - 0.5, py, pz)) return true;
                    if (cx >= x1 && vc.contains(x1 + 0.5 - cx, py - cy, pz - cz, 0.9) && rayClear(w, cx, cy, cz, x1 + 0.5, py, pz)) return true;
                    if (cy < y0 && vc.contains(px - cx, y0 - 0.5 - cy, pz2 - cz, 0.9) && rayClear(w, cx, cy, cz, px, y0 - 0.5, pz2)) return true;
                    if (cy >= y1 && vc.contains(px - cx, y1 + 0.5 - cy, pz2 - cz, 0.9) && rayClear(w, cx, cy, cz, px, y1 + 0.5, pz2)) return true;
                    if (cz < z0 && vc.contains(px - cx, py2 - cy, z0 - 0.5 - cz, 0.9) && rayClear(w, cx, cy, cz, px, py2, z0 - 0.5)) return true;
                    if (cz >= z1 && vc.contains(px - cx, py2 - cy, z1 + 0.5 - cz, 0.9) && rayClear(w, cx, cy, cz, px, py2, z1 + 0.5)) return true;
                    continue;
                }
                if (cx < x0 && rayClear(w, cx, cy, cz, x0 - 0.5, py, pz)) return true;
                if (cx >= x1 && rayClear(w, cx, cy, cz, x1 + 0.5, py, pz)) return true;
                if (cy < y0 && rayClear(w, cx, cy, cz, px, y0 - 0.5, pz2)) return true;
                if (cy >= y1 && rayClear(w, cx, cy, cz, px, y1 + 0.5, pz2)) return true;
                if (cz < z0 && rayClear(w, cx, cy, cz, px, py2, z0 - 0.5)) return true;
                if (cz >= z1 && rayClear(w, cx, cy, cz, px, py2, z1 + 0.5)) return true;
            }
        }
        return false;
    }

    private boolean shellX(WorldClient w, double cx, double cy, double cz, int x, int y0, int y1, int z0, int z1) {
        for (int y = y0; y < y1; y++) {
            for (int z = z0; z < z1; z++) {
                if (!isOpaque(w, x, y, z) && shellVoxelVisible(w, cx, cy, cz, x, y, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean shellY(WorldClient w, double cx, double cy, double cz, int y, int x0, int x1, int z0, int z1) {
        for (int x = x0; x < x1; x++) {
            for (int z = z0; z < z1; z++) {
                if (!isOpaque(w, x, y, z) && shellVoxelVisible(w, cx, cy, cz, x, y, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean shellZ(WorldClient w, double cx, double cy, double cz, int z, int x0, int x1, int y0, int y1) {
        for (int x = x0; x < x1; x++) {
            for (int y = y0; y < y1; y++) {
                if (!isOpaque(w, x, y, z) && shellVoxelVisible(w, cx, cy, cz, x, y, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Is any part of this non-solid shell block visible? Centre ray first; close to the camera (where a block covers
     * many pixels and can be partly visible through a narrow gap) also try four points near its corners.
     */
    private boolean shellVoxelVisible(WorldClient w, double cx, double cy, double cz, int x, int y, int z) {
        double mx = x + 0.5, my = y + 0.5, mz = z + 0.5;
        ViewCone vc = viewFilter.get()[0];
        if (vc != null && !vc.contains(mx - cx, my - cy, mz - cz, 0.9)) {
            return false; // off screen: doesn't count
        }
        if (rayClear(w, cx, cy, cz, mx, my, mz)) {
            return true;
        }
        double dx = mx - cx, dy = my - cy, dz = mz - cz;
        if (dx * dx + dy * dy + dz * dz > 32 * 32) {
            return false;
        }
        double k = 0.4;
        return rayClear(w, cx, cy, cz, mx - k, my - k, mz - k) || rayClear(w, cx, cy, cz, mx + k, my + k, mz - k)
                || rayClear(w, cx, cy, cz, mx + k, my - k, mz + k) || rayClear(w, cx, cy, cz, mx - k, my + k, mz + k);
    }

    /**
     * True if no opaque block lies strictly between the camera voxel and the target voxel.
     * The walk goes from the TARGET towards the camera: the set of blocks checked is the same, but a hidden target
     * (a cave, a mob behind a hill) usually hits rock within a few blocks of itself, whereas walking from the camera
     * first crosses all the open air above the ground. Hidden results, the expensive ones, get much cheaper.
     */
    private boolean rayClear(WorldClient w, double ox, double oy, double oz, double tx, double ty, double tz) {
        int[] depth = depthState.get();
        int need = depth[0];
        int solid = walk(w, tx, ty, tz, ox, oy, oz, need > 0 ? need : 1);
        if (solid == 0) {
            double[] wt = witnessState.get();
            wt[0] = tx;
            wt[1] = ty;
            wt[2] = tz;
            wt[3] = 0;
            return true;
        }
        if (need > 0 && solid < need) {
            depth[1] = 1; // blocked, but by a thin layer only
        }
        if (depth[2] != 0 && depth[4] > 0) {
            // Parallax: the ray is blocked k blocks from the target (L = ray length). Moving the camera by s shifts the
            // ray there by s*k/L, so it stays blocked while s*k/L < margin -> this ray tolerates margin*L/k of movement.
            double dx = ox - tx, dy = oy - ty, dz = oz - tz;
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double k = Math.max(1.0, len * (depth[3] + 1) / (double) depth[4]);
            double[] tol = tolState.get();
            tol[0] = Math.min(tol[0], SimplifyConfig.OCCLUSION.parallaxMargin * len / k);
        }
        return false;
    }

    /**
     * Terrain tests: {required buried depth (0 = don't measure), set to 1 when a blocked ray was too thin,
     * 1 = record parallax tolerance, first blocking step (out), total steps (out)}.
     */
    private final ThreadLocal<int[]> depthState = ThreadLocal.withInitial(() -> new int[5]);
    /** Last clear line of sight's end point and kind (0 ray, 1 close by, 2 out of range). Debug only. */
    private final ThreadLocal<double[]> witnessState = ThreadLocal.withInitial(() -> new double[4]);
    /** Smallest parallax tolerance of the blocked rays in the current section test. */
    private final ThreadLocal<double[]> tolState = ThreadLocal.withInitial(() -> new double[1]);
    private static final double DENSE = 24;

    /**
     * Voxel DDA from (ox,oy,oz) to (tx,ty,tz); neither end voxel is tested. Returns how many opaque blocks lie in
     * between, counting stops at {@code need} (or 48 blocks after the first one).
     */
    private int walk(WorldClient w, double ox, double oy, double oz, double tx, double ty, double tz, int need) {
        int x = floor(ox), y = floor(oy), z = floor(oz);
        int ex = floor(tx), ey = floor(ty), ez = floor(tz);
        double dx = tx - ox, dy = ty - oy, dz = tz - oz;

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);

        double tDeltaX = stepX != 0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;

        double tMaxX = stepX > 0 ? (x + 1 - ox) * tDeltaX : stepX < 0 ? (ox - x) * tDeltaX : Double.POSITIVE_INFINITY;
        double tMaxY = stepY > 0 ? (y + 1 - oy) * tDeltaY : stepY < 0 ? (oy - y) * tDeltaY : Double.POSITIVE_INFINITY;
        double tMaxZ = stepZ > 0 ? (z + 1 - oz) * tDeltaZ : stepZ < 0 ? (oz - z) * tDeltaZ : Double.POSITIVE_INFINITY;

        int steps = Math.abs(ex - x) + Math.abs(ey - y) + Math.abs(ez - z);
        int solid = 0, firstHit = -1;
        // Camera inside a solid block (spectator / noclip): the blocks around it have no faces towards you, so you
        // see straight through the solid stretch you're in. A ray only counts what it hits after leaving it.
        final boolean inSolid = camInSolid;
        int run = 0;
        int[] st = depthState.get();
        st[3] = 0;
        st[4] = steps;
        int csx = Integer.MIN_VALUE, csy = 0, csz = 0;
        OpacityCache.Section sec = OpacityCache.EMPTY;
        for (int i = 0; i < steps; i++) {
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    x += stepX;
                    tMaxX += tDeltaX;
                } else {
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                }
            } else if (tMaxY < tMaxZ) {
                y += stepY;
                tMaxY += tDeltaY;
            } else {
                z += stepZ;
                tMaxZ += tDeltaZ;
            }
            if (x == ex && y == ey && z == ez) {
                return inSolid ? solid - run : solid;
            }
            boolean opaque;
            if (y < 0 || y > 255) {
                opaque = false;
            } else {
                int sx = x >> 4, sy = y >> 4, sz = z >> 4;
                if (sx != csx || sy != csy || sz != csz) {
                    csx = sx;
                    csy = sy;
                    csz = sz;
                    sec = OpacityCache.get(w, sx, sy, sz);
                }
                opaque = sec.opaque(x, y, z);
                if (!opaque && sec.partial != null) {
                    // a slab or a stair: blocks the line only if the line really passes through its solid part
                    float[] pb = sec.partialBoxes(x, y, z);
                    opaque = pb != null && OpacityCache.segmentHits(pb, x, y, z, ox, oy, oz, tx, ty, tz);
                }
            }
            if (inSolid) {
                if (opaque) {
                    solid++;
                    run++;
                    if (firstHit < 0) {
                        firstHit = i;
                        st[3] = i;
                    }
                } else {
                    run = 0;
                }
                continue;
            }
            if (opaque) {
                if (++solid >= need) {
                    return solid;
                }
                if (firstHit < 0) {
                    firstHit = i;
                    st[3] = i;
                }
            }
            if (firstHit >= 0 && i - firstHit > 48) {
                return solid;
            }
        }
        return inSolid ? solid - run : solid;
    }

    private boolean isOpaque(WorldClient w, int x, int y, int z) {
        return OpacityCache.isOpaque(w, x, y, z);
    }

    static int ceil(double v) {
        int i = (int) v;
        return v > i ? i + 1 : i;
    }

    static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}
