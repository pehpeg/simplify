package com.simplify.client.cull;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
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
    private volatile KeyedResult sectionResult;

    private volatile double camX, camY, camZ;
    private volatile boolean camValid;
    private volatile boolean frozen;

    private volatile float lastPassMs;
    private volatile int lastObjects, lastObjectsHidden;
    private Thread thread;

    // Owned by the culling thread.
    private final Long2ByteOpenHashMap opacityCache = new Long2ByteOpenHashMap();

    private OcclusionCuller() {
    }

    // ------------------------------------------------------------------ camera / freeze

    public void setCamera(double x, double y, double z) {
        if (frozen && camValid) {
            return;
        }
        camX = x;
        camY = y;
        camZ = z;
        camValid = true;
    }

    public boolean isFrozen() {
        return frozen;
    }

    public void setFrozen(boolean f) {
        frozen = f;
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
        sectionResult = null;
        world = null;
        if (!frozen) {
            camValid = false; // keep the frozen viewpoint across an off/on toggle
        }
    }

    /** World unload: also drop the freeze. */
    public void reset() {
        frozen = false;
        clear();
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

    public KeyedResult sectionResult() {
        return sectionResult;
    }

    // ------------------------------------------------------------------ publishing (client/render thread)

    public void publishParticleCells(KeyedTargets t) {
        particleCells = t;
    }

    public void publishSections(KeyedTargets t) {
        sections = t;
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
            sectionResult = null;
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
        Cullable[] targets = new Cullable[cap];
        double[] boxes = new double[cap * 6];
        int n = 0;

        if (cfg.cullEntities) {
            for (int i = 0, s = entities.size(); i < s && n < cap; i++) {
                Entity e = entities.get(i);
                if (e == view) {
                    continue;
                }
                double dx = e.posX - cx, dy = e.posY - cy, dz = e.posZ - cz;
                if (dx * dx + dy * dy + dz * dz > r2) {
                    continue;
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

        snapshot = new Snapshot(targets, boxes, n);
    }

    private synchronized void ensureThread() {
        if (thread != null && thread.isAlive()) {
            return;
        }
        thread = new Thread(this, "Simplify Occlusion Culler");
        thread.setDaemon(true);
        thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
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

    private void pass(WorldClient w, double cx, double cy, double cz) {
        boolean wasHuge = opacityCache.size() > (1 << 18);
        opacityCache.clear();
        if (wasHuge) {
            opacityCache.trim(1 << 16); // don't keep a giant table around after one huge pass
        }
        SimplifyConfig.Occlusion cfg = SimplifyConfig.OCCLUSION;
        boolean camInsideOpaque = isOpaque(w, floor(cx), floor(cy), floor(cz));
        long now = System.nanoTime();

        // --- entities and block entities
        Snapshot snap = snapshot;
        int hiddenObjects = 0;
        if (snap != null) {
            for (int i = 0; i < snap.size; i++) {
                Cullable target = snap.targets[i];
                boolean visible = camInsideOpaque || isObjectVisible(w, cx, cy, cz, snap.boxes, i * 6, cfg.range);
                target.simplify$setOcclusionResult(!visible, now);
                if (!visible) {
                    hiddenObjects++;
                }
            }
            lastObjects = snap.size;
        } else {
            lastObjects = 0;
        }
        lastObjectsHidden = hiddenObjects;

        // --- particle cells
        KeyedTargets cells = particleCells;
        if (cells != null && cfg.cullParticles) {
            LongOpenHashSet hidden = new LongOpenHashSet();
            if (!camInsideOpaque) {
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

        // --- terrain sections
        KeyedTargets secs = sections;
        if (secs != null && cfg.cullTerrain) {
            LongOpenHashSet hidden = new LongOpenHashSet();
            if (!camInsideOpaque) {
                for (int i = 0; i < secs.size; i++) {
                    if (!isSectionVisible(w, cx, cy, cz, secs.boxes, i * 6)) {
                        hidden.add(secs.keys[i]);
                    }
                }
            }
            sectionResult = new KeyedResult(hidden, cx, cy, cz, secs.size);
        } else {
            sectionResult = null;
        }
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
        int x0 = floor(b[o]) - 1, y0 = floor(b[o + 1]) - 1, z0 = floor(b[o + 2]) - 1;
        int x1 = ceil(b[o + 3]) + 1, y1 = ceil(b[o + 4]) + 1, z1 = ceil(b[o + 5]) + 1; // exclusive
        SimplifyConfig.Occlusion cfg = SimplifyConfig.OCCLUSION;

        // Distance from camera to the box (0 if inside).
        double qx = Math.max(Math.max(x0 - cx, 0), cx - x1);
        double qy = Math.max(Math.max(y0 - cy, 0), cy - y1);
        double qz = Math.max(Math.max(z0 - cz, 0), cz - z1);
        double d2 = qx * qx + qy * qy + qz * qz;
        double min = Math.max(1.0, cfg.terrainMinDistance);
        if (d2 < min * min || d2 > (double) cfg.terrainRange * cfg.terrainRange) {
            return true;
        }

        if (cx < x0 && shellX(w, cx, cy, cz, x0 - 1, y0, y1, z0, z1)) return true;
        if (cx >= x1 && shellX(w, cx, cy, cz, x1, y0, y1, z0, z1)) return true;
        if (cy < y0 && shellY(w, cx, cy, cz, y0 - 1, x0, x1, z0, z1)) return true;
        if (cy >= y1 && shellY(w, cx, cy, cz, y1, x0, x1, z0, z1)) return true;
        if (cz < z0 && shellZ(w, cx, cy, cz, z0 - 1, x0, x1, y0, y1)) return true;
        if (cz >= z1 && shellZ(w, cx, cy, cz, z1, x0, x1, y0, y1)) return true;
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

    /** Voxel DDA. True if no opaque block lies strictly between the camera voxel and the target voxel. */
    private boolean rayClear(WorldClient w, double ox, double oy, double oz, double tx, double ty, double tz) {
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
                return true;
            }
            if (isOpaque(w, x, y, z)) {
                return false;
            }
        }
        return true;
    }

    private boolean isOpaque(WorldClient w, int x, int y, int z) {
        if (y < 0 || y > 255) {
            return false;
        }
        long key = ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (long) (y & 0xFFF);
        byte cached = opacityCache.get(key);
        if (cached != 0) {
            return cached == 2;
        }
        boolean opaque = false;
        try {
            Chunk chunk = w.getChunkProvider().getLoadedChunk(x >> 4, z >> 4);
            if (chunk != null && !chunk.isEmpty()) {
                IBlockState state = chunk.getBlockState(x, y, z);
                opaque = state.isOpaqueCube();
            }
        } catch (Throwable ignored) {
            // concurrent chunk unload: treat as see-through
        }
        opacityCache.put(key, opaque ? (byte) 2 : (byte) 1);
        return opaque;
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
