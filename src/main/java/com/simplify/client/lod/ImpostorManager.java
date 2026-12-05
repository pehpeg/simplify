package com.simplify.client.lod;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import com.simplify.client.Stats;
import com.simplify.client.cull.ClassFilter;
import com.simplify.client.cull.LodHolder;
import com.simplify.mixin.entity.RenderInvoker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.passive.EntitySheep;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.opengl.GL11;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * LOD3 "impostors": far-away mobs are drawn as one textured quad instead of their full model.
 * <p>
 * For each distinct mob look (entity class + texture, + fleece colour for sheep) the mob's own renderer draws it
 * once from 8 angles into a small off-screen texture. Because the real renderer is used, this works for modded
 * mobs without any per-mod code. Captures happen at the start of a frame, never inside the world pass, at most
 * two per frame. Until a mob's impostor is ready it simply renders at LOD2.
 * <p>
 * When drawn, the quad faces the camera (rotating around the vertical axis only), picks the angle closest to the
 * real viewing angle, and is lit through the lightmap with the mob's own brightness, so it darkens at night and
 * in caves exactly like the model would. Animation is frozen in the captured pose, which is why this is only used
 * far away.
 */
public final class ImpostorManager {
    private static final int ANGLES = 8;

    private static final class Impostor {
        final Framebuffer fb;
        final float size;   // world-space edge length of the square picture
        final boolean ok;

        Impostor(Framebuffer fb, float size, boolean ok) {
            this.fb = fb;
            this.size = size;
            this.ok = ok;
        }
    }

    private static final Map<Object, Impostor> CACHE = new HashMap<>();
    private static final ArrayDeque<Entity> QUEUE = new ArrayDeque<>();
    private static final Map<Object, Boolean> QUEUED = new HashMap<>();
    private static boolean capturing;
    private static int resolutionInUse = -1;

    /** True while an impostor picture is being captured: all LOD shortcuts must be off so the picture is complete. */
    public static boolean isCapturing() {
        return capturing;
    }

    public static boolean isEligible(Entity e) {
        return e instanceof EntityLivingBase && !e.isInvisible()
                && SimplifyConfig.ENTITIES.impostorDistance > 0
                && OpenGlHelper.isFramebufferEnabled()
                && !ClassFilter.isImpostorExempt(e.getClass());
    }

    public static int count() {
        return CACHE.size();
    }

    // ------------------------------------------------------------------ drawing (inside the entity pass)

    /** @return true if an impostor was drawn (caller then skips the real model). */
    public static boolean tryDraw(Entity e, float partialTicks) {
        Object key = keyOf(e);
        if (key == null) {
            return false;
        }
        Impostor imp = CACHE.get(key);
        if (imp == null) {
            request(e, key);
            return false;
        }
        if (!imp.ok) {
            return false;
        }

        double ex = e.lastTickPosX + (e.posX - e.lastTickPosX) * partialTicks - TileEntityRendererDispatcher.staticPlayerX;
        double ey = e.lastTickPosY + (e.posY - e.lastTickPosY) * partialTicks - TileEntityRendererDispatcher.staticPlayerY;
        double ez = e.lastTickPosZ + (e.posZ - e.lastTickPosZ) * partialTicks - TileEntityRendererDispatcher.staticPlayerZ;

        // Horizontal direction from the mob to the camera.
        double dx = -ex, dz = -ez;
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 1.0e-3) {
            return false;
        }
        float yawToCamera = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float bodyYaw = bodyYaw(e, partialTicks);
        int frame = Math.floorMod(Math.round((yawToCamera - bodyYaw) / (360f / ANGLES)), ANGLES);

        // Camera-facing billboard (vertical axis only). right = forward x up, forward = camera -> mob.
        double rx = dz / len, rz = -dx / len;
        double half = imp.size * 0.5;
        double y0 = ey - imp.size * 0.05, y1 = ey + imp.size * 0.95;
        float u0 = frame / (float) ANGLES, u1 = (frame + 1) / (float) ANGLES;

        int light = e.getBrightnessForRender();
        int sky = light >> 16 & 0xFFFF, block = light & 0xFFFF;

        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GlStateManager.bindTexture(imp.fb.framebufferTexture);
        GlStateManager.disableLighting();
        GlStateManager.enableAlpha();
        GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1f);
        GlStateManager.disableCull();
        GlStateManager.color(1f, 1f, 1f, 1f);

        Tessellator tess = Tessellator.getInstance();
        BufferBuilder b = tess.getBuffer();
        b.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_LMAP_COLOR);
        b.pos(ex - rx * half, y0, ez - rz * half).tex(u0, 0).lightmap(sky, block).color(1f, 1f, 1f, 1f).endVertex();
        b.pos(ex + rx * half, y0, ez + rz * half).tex(u1, 0).lightmap(sky, block).color(1f, 1f, 1f, 1f).endVertex();
        b.pos(ex + rx * half, y1, ez + rz * half).tex(u1, 1).lightmap(sky, block).color(1f, 1f, 1f, 1f).endVertex();
        b.pos(ex - rx * half, y1, ez - rz * half).tex(u0, 1).lightmap(sky, block).color(1f, 1f, 1f, 1f).endVertex();
        tess.draw();

        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        Stats.entImpostorsDrawn++;
        return true;
    }

    private static float bodyYaw(Entity e, float pt) {
        if (e instanceof EntityLivingBase) {
            EntityLivingBase l = (EntityLivingBase) e;
            return l.prevRenderYawOffset + (l.renderYawOffset - l.prevRenderYawOffset) * pt;
        }
        return e.prevRotationYaw + (e.rotationYaw - e.prevRotationYaw) * pt;
    }

    // ------------------------------------------------------------------ keys

    private static Object keyOf(Entity e) {
        LodHolder h = (LodHolder) e;
        Object key = h.simplify$getImpostorKey();
        if (key == null) {
            key = computeKey(e);
            h.simplify$setImpostorKey(key);
        }
        return key == NO_KEY ? null : key;
    }

    private static final Object NO_KEY = new Object();

    private static Object computeKey(Entity e) {
        try {
            Render<Entity> r = Minecraft.getMinecraft().getRenderManager().getEntityRenderObject(e);
            if (r == null) {
                return NO_KEY;
            }
            ResourceLocation tex = ((RenderInvoker) r).simplify$getEntityTexture(e);
            String k = e.getClass().getName() + "|" + tex;
            if (e instanceof EntitySheep) {
                EntitySheep s = (EntitySheep) e;
                k += "|" + s.getFleeceColor() + "|" + s.getSheared();
            }
            if (e instanceof EntityLivingBase && ((EntityLivingBase) e).isChild()) {
                k += "|child";
            }
            return k;
        } catch (Throwable t) {
            return NO_KEY;
        }
    }

    private static void request(Entity e, Object key) {
        if (QUEUED.containsKey(key) || CACHE.size() + QUEUE.size() >= SimplifyConfig.ENTITIES.impostorMaxTypes) {
            return;
        }
        QUEUED.put(key, Boolean.TRUE);
        QUEUE.add(e);
    }

    // ------------------------------------------------------------------ capturing (start of frame)

    /** RenderTickEvent START, before the world is drawn. */
    public static void processQueue() {
        Minecraft mc = Minecraft.getMinecraft();
        int res = SimplifyConfig.ENTITIES.impostorResolution;
        if (resolutionInUse != res) {
            clear();
            resolutionInUse = res;
        }
        if (mc.world == null || QUEUE.isEmpty()) {
            return;
        }
        for (int i = 0; i < 1 && !QUEUE.isEmpty(); i++) { // one per frame: spreads the cost of new mob types
            Entity e = QUEUE.poll();
            Object key = ((LodHolder) e).simplify$getImpostorKey();
            QUEUED.remove(key);
            if (key == null || key == NO_KEY || CACHE.containsKey(key) || e.isDead) {
                continue;
            }
            CACHE.put(key, capture(mc, e, res));
        }
    }

    private static Impostor capture(Minecraft mc, Entity e, int res) {
        Render<Entity> r = mc.getRenderManager().getEntityRenderObject(e);
        if (r == null) {
            return new Impostor(null, 0, false);
        }
        float size = Math.max(e.height, e.width * 1.4f) * 1.15f + 0.1f;
        Framebuffer fb = new Framebuffer(res * ANGLES, res, true);
        fb.setFramebufferColor(0f, 0f, 0f, 0f);
        fb.framebufferClear();
        boolean ok = true;

        GlStateManager.matrixMode(GL11.GL_PROJECTION);
        GlStateManager.pushMatrix();
        GlStateManager.loadIdentity();
        GlStateManager.ortho(-size * 0.5, size * 0.5, -size * 0.05, size * 0.95, -100, 100);
        GlStateManager.matrixMode(GL11.GL_MODELVIEW);
        GlStateManager.pushMatrix();
        GlStateManager.loadIdentity();

        fb.bindFramebuffer(false);
        mc.entityRenderer.disableLightmap();
        GlStateManager.disableFog();
        GlStateManager.enableDepth();
        GlStateManager.depthMask(true);
        GlStateManager.enableAlpha();
        GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1f);
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.color(1f, 1f, 1f, 1f);
        RenderHelper.enableStandardItemLighting();

        float body = bodyYaw(e, 1f);
        capturing = true;
        try {
            for (int i = 0; i < ANGLES; i++) {
                GlStateManager.viewport(i * res, 0, res, res);
                GlStateManager.pushMatrix();
                // Frame i shows the mob as seen from (i * 45 degrees) relative to the way its body faces.
                GlStateManager.rotate(body + i * (360f / ANGLES), 0f, 1f, 0f);
                r.doRender(e, 0, 0, 0, e.rotationYaw, 1f);
                GlStateManager.popMatrix();
            }
        } catch (Throwable t) {
            ok = false;
            Simplify.LOG.warn("Impostor capture failed for {}; it will use LOD2 instead", e.getClass().getName(), t);
        } finally {
            capturing = false;
        }

        RenderHelper.disableStandardItemLighting();
        GlStateManager.disableBlend();
        GlStateManager.color(1f, 1f, 1f, 1f);
        mc.getFramebuffer().bindFramebuffer(true);
        GlStateManager.matrixMode(GL11.GL_PROJECTION);
        GlStateManager.popMatrix();
        GlStateManager.matrixMode(GL11.GL_MODELVIEW);
        GlStateManager.popMatrix();

        if (!ok) {
            fb.deleteFramebuffer();
            return new Impostor(null, 0, false);
        }
        return new Impostor(fb, size, true);
    }

    /** World unload / resource reload / resolution change. */
    public static void clear() {
        for (Impostor imp : CACHE.values()) {
            if (imp.fb != null) {
                imp.fb.deleteFramebuffer();
            }
        }
        CACHE.clear();
        QUEUE.clear();
        QUEUED.clear();
    }

    private ImpostorManager() {
    }
}
