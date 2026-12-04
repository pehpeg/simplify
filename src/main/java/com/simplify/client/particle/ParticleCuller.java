package com.simplify.client.particle;

import com.simplify.SimplifyConfig;
import com.simplify.client.Stats;
import com.simplify.client.cull.ClassFilter;
import com.simplify.client.cull.DensityGrid;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.client.particle.Particle;
import net.minecraft.util.math.AxisAlignedBB;

import java.util.ArrayDeque;

/**
 * Particle distance culling, render-time density LOD and spawn-time density limiting.
 * Everything here runs on the client thread.
 */
public final class ParticleCuller {
    private static final DensityGrid LIVE = new DensityGrid();
    private static final Long2IntOpenHashMap SPAWNED_THIS_TICK = new Long2IntOpenHashMap();
    private static int liveTotal;
    private static int spawnedTotal;

    /** End of ParticleManager.updateEffects: recount live particles per cell. */
    public static void rebuild(ArrayDeque<Particle>[][] layers) {
        LIVE.reset(SimplifyConfig.PARTICLES.densityCellSize);
        SPAWNED_THIS_TICK.clear();
        spawnedTotal = 0;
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
                    LIVE.add(LIVE.key((bb.minX + bb.maxX) * 0.5, (bb.minY + bb.maxY) * 0.5, (bb.minZ + bb.maxZ) * 0.5));
                    total++;
                }
            }
        }
        liveTotal = total;
        Stats.setLiveParticles(total);
    }

    /** ParticleManager.addEffect: return false to drop the particle before it is ever queued or ticked. */
    public static boolean allowSpawn(Particle p) {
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
        if (!SimplifyConfig.enabled || ClassFilter.isParticleExempt(p.getClass())) {
            return true;
        }
        Stats.partChecked++;
        SimplifyConfig.Particles cfg = SimplifyConfig.PARTICLES;
        AxisAlignedBB bb = p.getBoundingBox();
        double cx = (bb.minX + bb.maxX) * 0.5, cy = (bb.minY + bb.maxY) * 0.5, cz = (bb.minZ + bb.maxZ) * 0.5;

        if (cfg.renderDistance > 0) {
            double dx = cx - Particle.interpPosX, dy = cy - Particle.interpPosY, dz = cz - Particle.interpPosZ;
            if (dx * dx + dy * dy + dz * dz > cfg.renderDistance * cfg.renderDistance) {
                Stats.partDistance++;
                return false;
            }
        }
        if (cfg.densityLodEnabled) {
            int factor = LIVE.thinningFactor(LIVE.key(cx, cy, cz), cfg.densityBudgetPerCell);
            if (!DensityGrid.keep(System.identityHashCode(p), factor)) {
                Stats.partDensity++;
                return false;
            }
        }
        return true;
    }

    private ParticleCuller() {
    }
}
