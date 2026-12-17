package com.simplify.client.cull;

import com.simplify.Simplify;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.math.BlockPos;

/**
 * Cave/terrain culling for the game's own chunk renderer - vanilla, or OptiFine, which keeps vanilla's renderer -
 * when Relictium isn't installed. Each frame the renderer adds every visible chunk section to its draw list once per
 * block layer; we skip the ones the culling found hidden (decided once per section per frame).
 *
 * <p>With OptiFine shaders, the shadow pass draws terrain from the sun's point of view: nothing is skipped there,
 * so shadows stay right.
 */
public final class VanillaTerrain {
    private VanillaTerrain() {
    }

    private static Long2BooleanOpenHashMap decided = new Long2BooleanOpenHashMap();
    /** Last frame's decisions: a section whose answer flips means VulkanMod-Next's kept list is out of date. */
    private static Long2BooleanOpenHashMap previous = new Long2BooleanOpenHashMap();
    private static boolean listBumped;
    private static java.lang.reflect.Method vulkanListChanged;
    private static boolean listChangedLookedUp;
    private static long decidedFrame = -1;
    private static boolean hooked;

    // OptiFine shaders: Shaders.isShadowPass (looked up once; absent without OptiFine)
    private static java.lang.reflect.Field shadowPass;
    private static boolean shadowLookedUp;

    private static Boolean optifine;

    private static java.lang.reflect.Method vulkanActive;
    private static boolean vulkanLookedUp;

    /**
     * Is VulkanMod-Next actually drawing terrain with Vulkan right now? It falls back to OpenGL on its own
     * (no Vulkan driver, Relictium/OptiFine installed, an error) - Simplify's culling works the same either way,
     * since both read the game's chunk list that Simplify filters.
     */
    public static Boolean vulkanTerrainActive() {
        if (!Simplify.vulkanModNextPresent) {
            return null;
        }
        if (!vulkanLookedUp) {
            vulkanLookedUp = true;
            try {
                vulkanActive = Class.forName("net.vulkanmodnext.client.TerrainHooks", false, VanillaTerrain.class.getClassLoader())
                        .getMethod("isTerrainActive");
            } catch (Throwable t) {
                vulkanActive = null;
            }
        }
        try {
            return vulkanActive != null && (Boolean) vulkanActive.invoke(null);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Which renderer Simplify is culling for, for F3 and the test report. */
    public static String rendererName() {
        if (Simplify.relictiumPresent) {
            return Simplify.vulkanModNextPresent ? "Relictium (VulkanMod-Next also installed: it switches its Vulkan renderer off)" : "Relictium";
        }
        Boolean vk = vulkanTerrainActive();
        if (vk != null) {
            return vk ? "VulkanMod-Next (Vulkan)" : "VulkanMod-Next (OpenGL fallback - Vulkan not running)";
        }
        return optifinePresent() ? "OptiFine" : "vanilla";
    }

    public static boolean optifinePresent() {
        if (optifine == null) {
            optifine = detectOptifine();
        }
        return optifine;
    }

    private static boolean detectOptifine() {
        try {
            Class.forName("optifine.OptiFineClassTransformer", false, VanillaTerrain.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            try {
                Class.forName("net.optifine.Config", false, VanillaTerrain.class.getClassLoader());
                return true;
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    private static boolean inShadowPass() {
        if (!shadowLookedUp) {
            shadowLookedUp = true;
            for (String c : new String[]{"net.optifine.shaders.Shaders", "shadersmod.client.Shaders"}) {
                try {
                    shadowPass = Class.forName(c).getField("isShadowPass");
                    break;
                } catch (Throwable ignored) {
                    // not there
                }
            }
        }
        if (shadowPass == null) {
            return false;
        }
        try {
            return shadowPass.getBoolean(null);
        } catch (Throwable t) {
            return false;
        }
    }

    /** From the ChunkRenderContainer mixin: should this section be left out of the draw list? */
    public static boolean skip(RenderChunk rc) {
        if (Simplify.relictiumPresent || rc == null || !TerrainCuller.isActive()) {
            return false;
        }
        if (!hooked) {
            hooked = true;
            TerrainCuller.setHooks(() -> {
            }, VanillaTerrain::forEachSection);
        }
        if (inShadowPass()) {
            return false;
        }
        long frame = TerrainCuller.frame();
        if (frame != decidedFrame) {
            decidedFrame = frame;
            Long2BooleanOpenHashMap t = previous;
            previous = decided;
            decided = t;
            decided.clear();
            listBumped = false;
        }
        BlockPos p = rc.getPosition();
        long key = TerrainCuller.pack(p.getX() >> 4, p.getY() >> 4, p.getZ() >> 4);
        if (decided.containsKey(key)) {
            return decided.get(key);
        }
        boolean s = TerrainCuller.shouldSkip(p.getX(), p.getY(), p.getZ(), p.getX() - 0.5f, p.getY() - 0.5f, p.getZ() - 0.5f,
                p.getX() + 15.5f, p.getY() + 15.5f, p.getZ() + 15.5f);
        decided.put(key, s);
        if (!listBumped && Simplify.vulkanModNextPresent && previous.containsKey(key) && previous.get(key) != s) {
            listBumped = true;
            noteVulkanListChanged();
        }
        return s;
    }

    /**
     * VulkanMod-Next keeps its packed draw list between frames and rebuilds it only when its own walk, its chunk slots
     * or the list's length change. Simplify hiding one section while revealing another keeps the length the same, so
     * without this it would draw the old list for up to 20 frames - a newly visible section missing for that long.
     */
    private static void noteVulkanListChanged() {
        if (!listChangedLookedUp) {
            listChangedLookedUp = true;
            try {
                vulkanListChanged = Class.forName("net.vulkanmodnext.client.TerrainHooks", false, VanillaTerrain.class.getClassLoader())
                        .getMethod("noteChunkListChanged");
            } catch (Throwable t) {
                Simplify.LOG.warn("VulkanMod-Next is installed but its list-changed hook wasn't found; Vulkan may draw a stale list briefly", t);
            }
        }
        if (vulkanListChanged != null) {
            try {
                vulkanListChanged.invoke(null);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean vulkanHooked;
    private static Object lastFlood;
    private static java.lang.reflect.Method vulkanRewalk;

    /**
     * Once per frame: give VulkanMod-Next's visibility walk Simplify's "sealed off" answer (so it stops at solid rock
     * instead of walking every cave), and when the flood fill changes ask it to walk again, so a cave that just opened
     * is walked into at once.
     */
    public static void vulkanFrame() {
        if (!Simplify.vulkanModNextPresent || Simplify.relictiumPresent) {
            return;
        }
        if (!vulkanHooked) {
            vulkanHooked = true;
            try {
                Class<?> c = Class.forName("net.vulkanmodnext.client.ExternalCulling", false, VanillaTerrain.class.getClassLoader());
                java.util.function.LongPredicate p = key -> {
                    int sx = (int) (key >> 42) << 10 >> 10;
                    int sz = (int) ((key >> 20) & 0x3FFFFF) << 10 >> 10;
                    int sy = (int) (key & 0xFFFFF) << 12 >> 12;
                    return OcclusionCuller.INSTANCE.sealedOff(sx, sy, sz);
                };
                c.getMethod("setSealed", java.util.function.LongPredicate.class).invoke(null, p);
                java.util.function.LongPredicate hidden = key -> {
                    int sx = (int) (key >> 42) << 10 >> 10;
                    int sz = (int) ((key >> 20) & 0x3FFFFF) << 10 >> 10;
                    int sy = (int) (key & 0xFFFFF) << 12 >> 12;
                    long v = OcclusionCuller.INSTANCE.decisionVersion();
                    long k = TerrainCuller.pack(sx, sy, sz);
                    boolean h = TerrainCuller.isActive() && OcclusionCuller.INSTANCE.isSectionHidden(k, (sx << 4) + 8, (sy << 4) + 8, (sz << 4) + 8);
                    if (h) {
                        TerrainCuller.noteExternalHidden(k, v);
                    } else {
                        TerrainCuller.noteExternalVersion(v);
                    }
                    return h;
                };
                java.util.function.LongSupplier version = OcclusionCuller.INSTANCE::decisionVersion;
                try {
                    c.getMethod("setHidden", java.util.function.LongPredicate.class, java.util.function.LongSupplier.class)
                            .invoke(null, hidden, version);
                    Simplify.LOG.info("VulkanMod-Next: it now leaves Simplify's hidden sections out of its layer lists itself");
                } catch (NoSuchMethodException ignored) {
                }
                vulkanRewalk = c.getMethod("requestRewalk");
                Simplify.LOG.info("VulkanMod-Next: its visibility walk now stops at sections Simplify finds sealed off");
            } catch (Throwable t) {
                Simplify.LOG.info("VulkanMod-Next has no ExternalCulling hook (not Simplify's copy?); walk pruning off");
            }
        }
        if (vulkanRewalk == null) {
            return;
        }
        Object f = OcclusionCuller.INSTANCE.floodResult();
        if (f != lastFlood) {
            lastFlood = f;
            try {
                vulkanRewalk.invoke(null);
                Minecraft mc = Minecraft.getMinecraft();
                if (mc.renderGlobal != null) {
                    mc.renderGlobal.setDisplayListEntitiesDirty();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** Every loaded section with something in it, for the culling thread. */
    private static void forEachSection(TerrainCuller.SectionVisitor v) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.renderGlobal == null) {
            return;
        }
        net.minecraft.client.renderer.ViewFrustum vf = ((com.simplify.mixin.misc.RenderGlobalFrustumAccessor) mc.renderGlobal).simplify$viewFrustum();
        if (vf == null || vf.renderChunks == null) {
            return;
        }
        for (RenderChunk rc : vf.renderChunks) {
            if (rc == null) {
                continue;
            }
            CompiledChunk cc = rc.getCompiledChunk();
            if (cc == null || cc == CompiledChunk.DUMMY || cc.isEmpty()) {
                continue;
            }
            BlockPos p = rc.getPosition();
            v.visit(p.getX(), p.getY(), p.getZ(), p.getX() - 0.5f, p.getY() - 0.5f, p.getZ() - 0.5f,
                    p.getX() + 15.5f, p.getY() + 15.5f, p.getZ() + 15.5f);
        }
    }
}
