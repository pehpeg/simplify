package com.simplify.client.cull;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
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
 * The client thread publishes a snapshot of nearby entities / block entities (with copied bounding boxes)
 * once per tick. A daemon thread walks voxel rays (Amanatides & Woo DDA) from the camera to sample points on
 * each box; if every ray hits an opaque full cube first, the object is flagged occluded. The render thread only
 * ever reads a volatile flag, so the frame never waits on this work.
 * <p>
 * Relictium already culls whole 16^3 sections with its visibility graph. This works at block precision, which
 * catches the common cases its graph can't: mobs in caves under you, chests behind a wall in the same section,
 * entities in the next room, etc.
 */
public final class OcclusionCuller implements Runnable {
    public static final OcclusionCuller INSTANCE = new OcclusionCuller();

    private static final class Snapshot {
        final Cullable[] targets;
        final double[] boxes; // 6 doubles per target
        final int size;
        final WorldClient world;

        Snapshot(Cullable[] targets, double[] boxes, int size, WorldClient world) {
            this.targets = targets;
            this.boxes = boxes;
            this.size = size;
            this.world = world;
        }
    }

    private volatile Snapshot snapshot;
    private volatile double camX, camY, camZ;
    private volatile boolean camValid;
    private volatile float lastPassMs;
    private volatile int lastPassTargets;
    private Thread thread;

    // Owned by the culling thread.
    private final Long2ByteOpenHashMap opacityCache = new Long2ByteOpenHashMap();

    private OcclusionCuller() {
    }

    public void setCamera(double x, double y, double z) {
        camX = x;
        camY = y;
        camZ = z;
        camValid = true;
    }

    public void clear() {
        snapshot = null;
        camValid = false;
    }

    public float lastPassMillis() {
        return lastPassMs;
    }

    public int lastPassTargets() {
        return lastPassTargets;
    }

    /** Client thread, once per tick. */
    public void publishSnapshot(Minecraft mc) {
        WorldClient world = mc.world;
        Entity view = mc.getRenderViewEntity();
        if (world == null || view == null) {
            clear();
            return;
        }
        ensureThread();

        SimplifyConfig.Occlusion cfg = SimplifyConfig.OCCLUSION;
        double range = cfg.range;
        double r2 = range * range;
        double cx = view.posX, cy = view.posY, cz = view.posZ;

        List<Entity> entities = world.loadedEntityList;
        List<TileEntity> tiles = world.loadedTileEntityList;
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

        snapshot = new Snapshot(targets, boxes, n, world);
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

    @Override
    public void run() {
        while (true) {
            try {
                Thread.sleep(Math.max(1, SimplifyConfig.OCCLUSION.passIntervalMs));
                Snapshot snap = snapshot;
                if (snap == null || !camValid || !SimplifyConfig.enabled || !SimplifyConfig.OCCLUSION.enabled) {
                    continue;
                }
                long t0 = System.nanoTime();
                pass(snap, camX, camY, camZ);
                lastPassMs = (System.nanoTime() - t0) / 1_000_000f;
                lastPassTargets = snap.size;
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                // World data can change under us; a failed pass just means no culling for a moment.
                Simplify.LOG.debug("Occlusion pass failed", t);
            }
        }
    }

    private void pass(Snapshot snap, double cx, double cy, double cz) {
        boolean wasHuge = opacityCache.size() > (1 << 17);
        opacityCache.clear();
        if (wasHuge) {
            opacityCache.trim(1 << 16); // don't keep a giant table around after one huge pass
        }
        WorldClient world = snap.world;
        boolean camInsideOpaque = isOpaque(world, floor(cx), floor(cy), floor(cz));
        double range = SimplifyConfig.OCCLUSION.range;
        long now = System.nanoTime();

        for (int i = 0; i < snap.size; i++) {
            Cullable target = snap.targets[i];
            if (camInsideOpaque) {
                // Spectator / suffocating: rays are meaningless, show everything.
                target.simplify$setOcclusionResult(false, now);
                continue;
            }
            int o = i * 6;
            boolean visible = isBoxVisible(world, cx, cy, cz,
                    snap.boxes[o], snap.boxes[o + 1], snap.boxes[o + 2],
                    snap.boxes[o + 3], snap.boxes[o + 4], snap.boxes[o + 5], range);
            target.simplify$setOcclusionResult(!visible, now);
        }
    }

    private boolean isBoxVisible(WorldClient w, double cx, double cy, double cz,
                                 double x0, double y0, double z0, double x1, double y1, double z1, double range) {
        // Camera inside or touching the box.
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

        // Center first (cheapest common hit), then corners pulled slightly inwards.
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
        // Larger objects: also try face centres so a window onto the middle of a big mob counts.
        if (SimplifyConfig.OCCLUSION.sampleFaceCenters && (sx > 1.5 || sy > 1.5 || sz > 1.5)) {
            return rayClear(w, cx, cy, cz, ax, my, mz) || rayClear(w, cx, cy, cz, bx, my, mz)
                    || rayClear(w, cx, cy, cz, mx, ay, mz) || rayClear(w, cx, cy, cz, mx, by, mz)
                    || rayClear(w, cx, cy, cz, mx, my, az) || rayClear(w, cx, cy, cz, mx, my, bz);
        }
        return false;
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

    private static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}
