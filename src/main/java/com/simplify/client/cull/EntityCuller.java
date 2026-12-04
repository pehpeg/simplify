package com.simplify.client.cull;

import com.simplify.SimplifyConfig;
import com.simplify.client.Stats;
import com.simplify.client.debug.DebugRenderer;
import com.simplify.client.lod.ImpostorManager;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityHanging;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.item.EntityXPOrb;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.world.World;

import java.util.List;

/**
 * Decides, per entity per frame, whether to skip it and at what level of detail to draw it.
 * Called from RenderManager.shouldRender, which both vanilla and Relictium's entity loop use,
 * so it stacks on top of Relictium's chunk-visibility test instead of replacing it.
 */
public final class EntityCuller {
    private static final DensityGrid GRID = new DensityGrid();
    private static long frame;
    private static long gridFrame = -1;
    private static boolean worldPassDone;

    public static void beginFrame() {
        frame++;
        worldPassDone = false;
    }

    /** Called from RenderWorldLastEvent: anything rendered after this (GUIs, hand) gets full detail. */
    public static void endWorldPass() {
        worldPassDone = true;
    }

    public static long frame() {
        return frame;
    }

    public static boolean isLodValid(long stampedFrame) {
        return stampedFrame == frame && !worldPassDone;
    }

    public static long occlusionTtlNanos() {
        return SimplifyConfig.OCCLUSION.resultLifetimeMs * 1_000_000L;
    }

    /** True if an LOD-gated feature should be skipped. {@code atLod == 0} means "never skip". */
    public static boolean skipAt(int entityLod, int atLod) {
        return atLod > 0 && entityLod >= atLod;
    }

    public static boolean isWorldPassDone() {
        return worldPassDone;
    }

    /**
     * Cached per-frame decision. Several hooks can ask about the same entity in one frame
     * (shouldRender, renderEntityStatic, outline/multipass passes); only the first one computes.
     */
    public static boolean decide(Entity e, double camX, double camY, double camZ) {
        LodHolder h = (LodHolder) e;
        if (h.simplify$getCullFrame() == frame) {
            return h.simplify$wasCulled();
        }
        boolean culled = shouldCull(e, camX, camY, camZ);
        h.simplify$setCullResult(frame, culled);
        return culled;
    }

    /** @return true if the entity should NOT be rendered. Always sets the entity's LOD. */
    public static boolean shouldCull(Entity e, double camX, double camY, double camZ) {
        LodHolder lodHolder = (LodHolder) e;
        if (!SimplifyConfig.enabled) {
            lodHolder.simplify$setLod(0);
            return false;
        }

        Minecraft mc = Minecraft.getMinecraft();
        Entity view = mc.getRenderViewEntity();
        if (e == view || view == null) {
            lodHolder.simplify$setLod(0);
            return false;
        }
        Stats.entChecked++;

        SimplifyConfig.Entities cfg = SimplifyConfig.ENTITIES;
        boolean isPlayer = e instanceof EntityPlayer;
        boolean lodEligible = !isPlayer || cfg.lodAffectsPlayers;
        boolean important = (cfg.exemptGlowing && e.isGlowing())
                || (cfg.exemptAlwaysNamed && e.getAlwaysRenderNameTagForRender())
                || (cfg.exemptBosses && !e.isNonBoss())
                || (cfg.exemptRiding && e.isRidingOrBeingRiddenBy(view));

        double dx = e.posX - camX, dy = e.posY - camY, dz = e.posZ - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;

        // 1) Per-type distance limits.
        if (cfg.distanceCulling && !important) {
            double max;
            if (e instanceof EntityItem) {
                max = cfg.itemMaxDistance;
            } else if (e instanceof EntityXPOrb) {
                max = cfg.xpOrbMaxDistance;
            } else if (e instanceof EntityHanging) {
                max = cfg.hangingMaxDistance;
            } else if (!isPlayer) {
                max = cfg.otherMaxDistance;
            } else {
                max = 0;
            }
            if (max > 0 && distSq > max * max) {
                Stats.entDistance++;
                DebugRenderer.record(e.getRenderBoundingBox(), DebugRenderer.Reason.DISTANCE);
                return true;
            }
        }

        // 2) Raycast occlusion (results produced by the background thread).
        SimplifyConfig.Occlusion occ = SimplifyConfig.OCCLUSION;
        if (occ.enabled && occ.cullEntities && !important
                && distSq > occ.minDistance * occ.minDistance
                && ((Cullable) e).simplify$isOccluded(System.nanoTime())) {
            Stats.entOccluded++;
            DebugRenderer.record(e.getRenderBoundingBox(), DebugRenderer.Reason.OCCLUDED);
            return true;
        }

        // 3) Distance LOD.
        int lod = 0;
        if (cfg.lodEnabled && lodEligible) {
            if (distSq > cfg.lod2Distance * cfg.lod2Distance) {
                lod = 2;
            } else if (distSq > cfg.lod1Distance * cfg.lod1Distance) {
                lod = 1;
            }
        }

        // 3b) LOD3 impostors for far living mobs.
        if (cfg.lodEnabled && lodEligible && cfg.impostorDistance > 0
                && distSq > cfg.impostorDistance * cfg.impostorDistance && ImpostorManager.isEligible(e)) {
            lod = 3;
        }

        // 4) High-density LOD.
        if (cfg.densityLodEnabled && !important && lodEligible
                && distSq > cfg.densityMinDistance * cfg.densityMinDistance) {
            ensureGrid(mc.world, camX, camY, camZ);
            int factor = GRID.thinningFactor(GRID.key(e.posX, e.posY, e.posZ), cfg.densityBudgetPerCell);
            if (!DensityGrid.keep(e.getEntityId(), factor)) {
                if (cfg.densityMode == SimplifyConfig.DensityMode.HIDE) {
                    Stats.entDensity++;
                    DebugRenderer.record(e.getRenderBoundingBox(), DebugRenderer.Reason.DENSITY);
                    return true;
                }
                // Crowd members over budget: LOD2 nearby, impostors only from half the impostor distance on.
                double half = cfg.impostorDistance * 0.5;
                boolean farEnough = cfg.impostorDistance > 0 && distSq > half * half;
                lod = Math.max(lod, farEnough && ImpostorManager.isEligible(e) ? 3 : 2);
            }
        }

        // Preview override (debug.forceLod).
        int forced = SimplifyConfig.DEBUG.forceLod;
        if (forced >= 0 && lodEligible && !important) {
            lod = forced == 3 && !ImpostorManager.isEligible(e) ? 2 : forced;
        }

        if (lod == 1) {
            Stats.entLod1++;
            DebugRenderer.record(e.getRenderBoundingBox(), DebugRenderer.Reason.LOD1);
        } else if (lod == 2) {
            Stats.entLod2++;
            DebugRenderer.record(e.getRenderBoundingBox(), DebugRenderer.Reason.LOD2);
        } else if (lod == 3) {
            Stats.entLod3++;
            DebugRenderer.record(e.getRenderBoundingBox(), DebugRenderer.Reason.LOD3);
        }
        lodHolder.simplify$setLod(lod);
        return false;
    }

    private static void ensureGrid(World world, double camX, double camY, double camZ) {
        if (gridFrame == frame || world == null) {
            return;
        }
        gridFrame = frame;
        SimplifyConfig.Entities cfg = SimplifyConfig.ENTITIES;
        GRID.reset(cfg.densityCellSize);
        double r2 = cfg.densityScanRange * cfg.densityScanRange;
        List<Entity> list = world.loadedEntityList;
        for (int i = 0, n = list.size(); i < n; i++) {
            Entity e = list.get(i);
            if (e instanceof EntityPlayer && !cfg.lodAffectsPlayers) {
                continue;
            }
            double dx = e.posX - camX, dy = e.posY - camY, dz = e.posZ - camZ;
            if (dx * dx + dy * dy + dz * dz < r2) {
                GRID.add(GRID.key(e.posX, e.posY, e.posZ));
            }
        }
    }

    // ---------------------------------------------------------------- block entities

    /** @return true if the block entity should NOT be rendered. */
    public static boolean shouldCullTile(TileEntity te, double camX, double camY, double camZ, int destroyStage) {
        if (!SimplifyConfig.enabled || destroyStage >= 0) {
            return false;
        }
        double vanillaDistSq = te.getDistanceSq(camX, camY, camZ);
        if (vanillaDistSq >= te.getMaxRenderDistanceSquared()) {
            return false; // vanilla skips this one anyway; nothing for us to save or count
        }
        Stats.teChecked++;
        if (ClassFilter.isTileExempt(te.getClass())) {
            return false;
        }
        AxisAlignedBB bb = te.getRenderBoundingBox();
        if (bb == TileEntity.INFINITE_EXTENT_AABB || isInfinite(bb)) {
            return false;
        }

        double distSq = vanillaDistSq;
        SimplifyConfig.TileEntities tcfg = SimplifyConfig.TILE_ENTITIES;
        double mult = tcfg.distanceMultiplier;
        if (tcfg.distanceCulling && mult < 1.0 && distSq > te.getMaxRenderDistanceSquared() * mult * mult) {
            Stats.teDistance++;
            DebugRenderer.record(bb, DebugRenderer.Reason.DISTANCE);
            return true;
        }

        SimplifyConfig.Occlusion occ = SimplifyConfig.OCCLUSION;
        if (occ.enabled && occ.cullTileEntities
                && distSq > occ.minDistance * occ.minDistance
                && ((Cullable) te).simplify$isOccluded(System.nanoTime())) {
            Stats.teOccluded++;
            DebugRenderer.record(bb, DebugRenderer.Reason.OCCLUDED);
            return true;
        }
        return false;
    }

    static boolean isInfinite(AxisAlignedBB b) {
        return Double.isInfinite(b.minX) || Double.isInfinite(b.minY) || Double.isInfinite(b.minZ)
                || Double.isInfinite(b.maxX) || Double.isInfinite(b.maxY) || Double.isInfinite(b.maxZ);
    }

    private EntityCuller() {
    }
}
