package com.simplify.client.particle;

import com.simplify.SimplifyConfig;
import com.simplify.client.Stats;
import com.simplify.client.cull.ClassFilter;
import com.simplify.client.cull.DensityGrid;
import com.simplify.client.cull.OcclusionCuller;
import com.simplify.client.lod.AdaptiveBudget;
import net.minecraft.client.renderer.culling.Frustum;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.client.particle.Particle;
import net.minecraft.util.math.AxisAlignedBB;

import java.util.ArrayDeque;

/**
 * Particle distance culling, occlusion culling (per grid cell), render-time density LOD and spawn-time density limiting.
 * Everything here runs on the client thread.
 */
public final class ParticleCuller {
    private static final DensityGrid LIVE = new DensityGrid();
    private static final Long2IntOpenHashMap SPAWNED_THIS_TICK = new Long2IntOpenHashMap();
    private static int liveTotal;
    private static int spawnedTotal;
    private static final LongArrayList CELL_KEYS = new LongArrayList();
    private static final DoubleArrayList CELL_BOXES = new DoubleArrayList();

    // Adaptive particle LOD
    private static final AdaptiveBudget BUDGET = new AdaptiveBudget();
    private static final int[] BUDGETS = new int[1];
    private static final float[] TARGETS = new float[1];
    private static float nearCut = Float.POSITIVE_INFINITY;
    private static int adaptiveFactor = 1;
    private static Frustum frustum;
    private static boolean frustumValid;

    /** Start of every frame: turn last frame's on-screen particle count into a thinning factor. */
    public static void beginFrame() {
        int b = SimplifyConfig.PARTICLES.adaptiveBudget;
        BUDGETS[0] = Math.max(1, b / 2);
        BUDGET.finishFrame(BUDGETS, TARGETS);
        int n = BUDGET.lastCount();
        if (b <= 0 || n <= b) {
            adaptiveFactor = 1;
            nearCut = AdaptiveBudget.smooth(nearCut, Float.POSITIVE_INFINITY);
        } else {
            // nearest b/2 always drawn; the remaining (n - b/2) thinned down to about b/2
            int half = Math.max(1, b / 2);
            int ratio = (n - half + half - 1) / half;
            adaptiveFactor = ratio <= 1 ? 1 : Integer.highestOneBit(ratio - 1) << 1;
            nearCut = AdaptiveBudget.smooth(nearCut, TARGETS[0]);
        }
        frustumValid = false;
    }

    public static int adaptiveFactor() {
        return adaptiveFactor;
    }

    public static float adaptiveNearCut() {
        return nearCut;
    }

    public static int adaptiveCount() {
        return BUDGET.lastCount();
    }

    /** End of ParticleManager.updateEffects: recount live particles per cell. */
    public static void rebuild(ArrayDeque<Particle>[][] layers) {
        long t = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.PARTICLES);
        try {
            rebuildImpl(layers);
        } finally {
            com.simplify.client.bench.SelfTime.stop(t);
        }
    }

    private static void rebuildImpl(ArrayDeque<Particle>[][] layers) {
        LIVE.reset(SimplifyConfig.PARTICLES.densityCellSize);
        SPAWNED_THIS_TICK.clear();
        spawnedTotal = 0;
        CELL_KEYS.clear();
        CELL_BOXES.clear();
        int total = 0;
        if (!SimplifyConfig.enabled) {
            liveTotal = 0;
            Stats.setLiveParticles(0);
            return;
        }
        for (ArrayDeque<Particle>[] layer : layers) {
            for (ArrayDeque<Particle> queue : layer) {
                for (Particle p : queue) {
                    AxisAlignedBB bb = p.getBoundingBox();
                    double x = (bb.minX + bb.maxX) * 0.5, y = (bb.minY + bb.maxY) * 0.5, z = (bb.minZ + bb.maxZ) * 0.5;
                    long key = LIVE.key(x, y, z);
                    if (LIVE.add(key) == 0) {
                        // first particle in this cell: queue the cell for occlusion testing
                        double cs = LIVE.cellSize();
                        double x0 = LIVE.cellMin(x), y0 = LIVE.cellMin(y), z0 = LIVE.cellMin(z);
                        CELL_KEYS.add(key);
                        CELL_BOXES.add(x0);
                        CELL_BOXES.add(y0);
                        CELL_BOXES.add(z0);
                        CELL_BOXES.add(x0 + cs);
                        CELL_BOXES.add(y0 + cs);
                        CELL_BOXES.add(z0 + cs);
                    }
                    total++;
                }
            }
        }
        liveTotal = total;
        Stats.setLiveParticles(total);
        if (SimplifyConfig.OCCLUSION.enabled && SimplifyConfig.OCCLUSION.cullParticles && !CELL_KEYS.isEmpty()) {
            OcclusionCuller.INSTANCE.publishParticleCells(new OcclusionCuller.KeyedTargets(
                    CELL_KEYS.toLongArray(), CELL_BOXES.toDoubleArray(), CELL_KEYS.size()));
        } else {
            OcclusionCuller.INSTANCE.publishParticleCells(null);
        }
    }

    /** Boxes (6 doubles each) of particle cells currently hidden by occlusion, for the cull-box debug view. */
    public static double[] hiddenCellBoxes() {
        OcclusionCuller oc = OcclusionCuller.INSTANCE;
        OcclusionCuller.KeyedResult r = oc.particleResult();
        if (r == null || r.hidden.isEmpty() || !oc.isFresh(r)) {
            return new double[0];
        }
        DoubleArrayList out = new DoubleArrayList();
        for (int i = 0, n = CELL_KEYS.size(); i < n; i++) {
            if (r.hidden.contains(CELL_KEYS.getLong(i))) {
                for (int k = 0; k < 6; k++) {
                    out.add(CELL_BOXES.getDouble(i * 6 + k));
                }
            }
        }
        return out.toDoubleArray();
    }

    /** ParticleManager.addEffect: return false to drop the particle before it is ever queued or ticked. */
    public static boolean allowSpawn(Particle p) {
        long t = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.PARTICLES);
        try {
            return allowSpawnImpl(p);
        } finally {
            com.simplify.client.bench.SelfTime.stop(t);
        }
    }

    private static boolean allowSpawnImpl(Particle p) {
        if (!SimplifyConfig.enabled || p == null || ClassFilter.isParticleExempt(p.getClass())) {
            return true;
        }
        SimplifyConfig.Particles cfg = SimplifyConfig.PARTICLES;
        if (cfg.globalCap > 0 && liveTotal + spawnedTotal >= cfg.globalCap) {
            Stats.partSpawnDropped++;
            return false;
        }
        if (cfg.spawnCapPerCell > 0) {
            AxisAlignedBB bb = p.getBoundingBox();
            long key = LIVE.key((bb.minX + bb.maxX) * 0.5, (bb.minY + bb.maxY) * 0.5, (bb.minZ + bb.maxZ) * 0.5);
            if (LIVE.count(key) + SPAWNED_THIS_TICK.get(key) >= cfg.spawnCapPerCell) {
                Stats.partSpawnDropped++;
                return false;
            }
            SPAWNED_THIS_TICK.addTo(key, 1);
        }
        spawnedTotal++;
        return true;
    }

    /** Wraps each Particle.renderParticle call (chained with Relictium's frustum check). */
    public static boolean shouldRender(Particle p) {
        long t = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.PARTICLES);
        try {
            return shouldRenderImpl(p);
        } finally {
            com.simplify.client.bench.SelfTime.stop(t);
        }
    }

    private static boolean shouldRenderImpl(Particle p) {
        if (!SimplifyConfig.enabled || ClassFilter.isParticleExempt(p.getClass())) {
            return true;
        }
        Stats.partChecked++;
        SimplifyConfig.Particles cfg = SimplifyConfig.PARTICLES;
        AxisAlignedBB bb = p.getBoundingBox();
        double cx = (bb.minX + bb.maxX) * 0.5, cy = (bb.minY + bb.maxY) * 0.5, cz = (bb.minZ + bb.maxZ) * 0.5;

        double dx = cx - Particle.interpPosX, dy = cy - Particle.interpPosY, dz = cz - Particle.interpPosZ;
        double d2 = dx * dx + dy * dy + dz * dz;
        if (cfg.renderDistance > 0 && d2 > cfg.renderDistance * cfg.renderDistance) {
            Stats.partDistance++;
            return false;
        }
        long key = LIVE.key(cx, cy, cz);
        SimplifyConfig.Occlusion occ = SimplifyConfig.OCCLUSION;
        if (occ.enabled && occ.cullParticles) {
            OcclusionCuller oc = OcclusionCuller.INSTANCE;
            OcclusionCuller.KeyedResult r = oc.particleResult();
            if (r != null && r.hidden.contains(key) && oc.isFresh(r)) {
                Stats.partOccluded++;
                return false;
            }
        }
        if (cfg.densityLodEnabled) {
            int factor = LIVE.thinningFactor(key, cfg.densityBudgetPerCell);
            if (!DensityGrid.keep(System.identityHashCode(p), factor)) {
                Stats.partDensity++;
                return false;
            }
        }
        if (cfg.adaptiveBudget > 0) {
            if (!frustumValid) {
                frustumValid = true;
                frustum = new Frustum(); // current world-pass matrices
                frustum.setPosition(Particle.interpPosX, Particle.interpPosY, Particle.interpPosZ);
            }
            if (frustum.isBoxInFrustum(bb.minX - 0.5, bb.minY - 0.5, bb.minZ - 0.5, bb.maxX + 0.5, bb.maxY + 0.5, bb.maxZ + 0.5)) {
                BUDGET.add(d2);
                if (adaptiveFactor > 1 && d2 > (double) nearCut * nearCut
                        && !DensityGrid.keep(System.identityHashCode(p) * 31 + 0x5bd1e995, adaptiveFactor)) {
                    Stats.partAdaptive++;
                    return false;
                }
            }
        }
        return true;
    }

    private ParticleCuller() {
    }
}
