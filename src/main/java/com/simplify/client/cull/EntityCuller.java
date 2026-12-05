package com.simplify.client.cull;

import com.simplify.SimplifyConfig;
import com.simplify.client.Stats;
import com.simplify.client.debug.DebugRenderer;
import com.simplify.client.lod.AdaptiveBudget;
import com.simplify.client.lod.ImpostorManager;
import net.minecraft.client.renderer.culling.Frustum;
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

    // Adaptive LOD: distances of the Nth-nearest on-screen mob last frame, smoothed.
    private static final AdaptiveBudget BUDGET = new AdaptiveBudget();
    private static final float[] TARGETS = new float[3];
    private static final int[] BUDGETS = new int[3];
    private static float cut1 = Float.POSITIVE_INFINITY, cut2 = Float.POSITIVE_INFINITY, cut3 = Float.POSITIVE_INFINITY;
    private static Frustum frustum;
    private static long frustumFrame = -1;

    public static void beginFrame() {
        SimplifyConfig.Entities cfg = SimplifyConfig.ENTITIES;
        BUDGETS[0] = cfg.fullDetailBudget;
        BUDGETS[1] = Math.max(BUDGETS[0], cfg.lod1Budget);
        BUDGETS[2] = Math.max(BUDGETS[1], cfg.lod2Budget);
        BUDGET.finishFrame(BUDGETS, TARGETS);
        cut1 = AdaptiveBudget.smooth(cut1, TARGETS[0]);
        cut2 = AdaptiveBudget.smooth(cut2, TARGETS[1]);
        cut3 = AdaptiveBudget.smooth(cut3, TARGETS[2]);
        frame++;
        worldPassDone = false;
    }

    /** For F3: on-screen mob count last frame and the current adaptive cutoffs. */
    public static int adaptiveCount() {
        return BUDGET.lastCount();
    }

    public static float cut(int level) {
        return level == 1 ? cut1 : level == 2 ? cut2 : cut3;
    }

    private static boolean onScreen(Entity e, double camX, double camY, double camZ) {
        if (frustumFrame != frame) {
            frustumFrame = frame;
            frustum = new Frustum(); // built from the current world-pass matrices
            frustum.setPosition(camX, camY, camZ);
        }
        return frustum.isBoundingBoxInFrustum(e.getRenderBoundingBox());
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
        long t = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.ENTITIES);
        try {
            return decideImpl(e, camX, camY, camZ);
        } finally {
            com.simplify.client.bench.SelfTime.stop(t);
        }
    }

    private static boolean decideImpl(Entity e, double camX, double camY, double camZ) {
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
        Class<?> cls = e.getClass();
        // User blacklists (entities.neverLod / neverCull), matched against the class and its superclasses.
        boolean lodEligible = (!isPlayer || cfg.lodAffectsPlayers) && !EntityRules.neverLod(cls);
        boolean important = EntityRules.neverCull(cls)
                || (cfg.exemptGlowing && e.isGlowing())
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

        // 3) Distance LOD. With adaptive LOD, crowds pull each level closer (never further than configured).
        double l1 = cfg.lod1Distance, l2 = cfg.lod2Distance, l3 = cfg.impostorDistance;
        if (cfg.adaptiveLod) {
            l1 = Math.min(l1, cut1);
            l2 = Math.min(l2, Math.max(cfg.adaptiveLod2MinDistance, cut2));
            if (l3 > 0) {
                l3 = Math.min(l3, Math.max(cfg.adaptiveLod3MinDistance, cut3));
            }
        }
        int lod = 0;
        if (cfg.lodEnabled && lodEligible) {
            if (distSq > l2 * l2) {
                lod = 2;
            } else if (distSq > l1 * l1) {
                lod = 1;
            }
            // 3b) LOD3 impostors for far (or crowded) living mobs.
            if (l3 > 0 && distSq > l3 * l3 && ImpostorManager.isEligible(e)) {
                lod = 3;
            }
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

        // Count this mob towards next frame's adaptive budget if it will actually be on screen.
        if (cfg.adaptiveLod && lodEligible && !important && onScreen(e, camX, camY, camZ)) {
            BUDGET.add(distSq);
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
        long t = com.simplify.client.bench.SelfTime.start(com.simplify.client.bench.SelfTime.BLOCK_ENTITIES);
        try {
            return shouldCullTileImpl(te, camX, camY, camZ, destroyStage);
        } finally {
            com.simplify.client.bench.SelfTime.stop(t);
        }
    }

    private static boolean shouldCullTileImpl(TileEntity te, double camX, double camY, double camZ, int destroyStage) {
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
