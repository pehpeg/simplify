package com.simplify.client.anim;

import com.simplify.SimplifyConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.entity.Entity;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Remembers the pose a model was put in for one creature (every part's rotation, position, offset,
 * scale and visibility), so a pose worked out moments ago can be put back instead of worked out again.
 * Used for Ice and Fire's Tabula models, whose animator lerps every part through its poses on each call.
 */
public final class PoseCache {
    private PoseCache() {}

    private static final int PER_PART = 13;
    private static final Map<Entity, Pose> POSES = new WeakHashMap<>();
    private static Field scaleX, scaleY, scaleZ;
    private static Class<?> advanced;
    private static boolean reflectFailed, broken;

    public static long reused, computed;

    private static final class Pose {
        ModelBase model;
        float[] data = new float[0];
        int parts;
        long time;
        long frame;
    }

    private static boolean on() {
        return !broken && SimplifyConfig.enabled && SimplifyConfig.throttleModelAnimation;
    }

    private static long frameKey(Entity e) {
        Minecraft mc = Minecraft.getMinecraft();
        return (e.world == null ? 0L : e.world.getTotalWorldTime()) * 1_000_003L + Float.floatToIntBits(mc.getRenderPartialTicks());
    }

    private static long intervalNanos(Entity e) {
        Entity view = Minecraft.getMinecraft().getRenderViewEntity();
        double d2 = view == null ? 0 : view.getDistanceSq(e);
        if (d2 < 16 * 16) return 1_000_000_000L / 144;
        if (d2 < 48 * 48) return 1_000_000_000L / 60;
        return 1_000_000_000L / 30;
    }

    /** True if a recent pose for this creature was put back, so the animator needn't run. */
    public static boolean reuse(ModelBase model, Entity entity) {
        if (!on() || entity == null) return false;
        try {
            Pose p = POSES.get(entity);
            if (p == null || p.model != model || p.parts != model.boxList.size()) return false;
            long now = System.nanoTime();
            if (p.frame != frameKey(entity) && now - p.time >= intervalNanos(entity)) return false;
            apply(model, p);
            reused++;
            return true;
        } catch (Throwable t) {
            fail(t);
            return false;
        }
    }

    /** After the animator ran: remember the pose it produced. */
    public static void store(ModelBase model, Entity entity) {
        if (!on() || entity == null) return;
        try {
            Pose p = POSES.get(entity);
            if (p == null) POSES.put(entity, p = new Pose());
            List<ModelRenderer> parts = model.boxList;
            int n = parts.size();
            if (p.data.length < n * PER_PART) p.data = new float[n * PER_PART];
            p.model = model;
            p.parts = n;
            p.time = System.nanoTime();
            p.frame = frameKey(entity);
            float[] d = p.data;
            for (int i = 0, o = 0; i < n; i++, o += PER_PART) {
                ModelRenderer r = parts.get(i);
                d[o] = r.rotateAngleX; d[o + 1] = r.rotateAngleY; d[o + 2] = r.rotateAngleZ;
                d[o + 3] = r.rotationPointX; d[o + 4] = r.rotationPointY; d[o + 5] = r.rotationPointZ;
                d[o + 6] = r.offsetX; d[o + 7] = r.offsetY; d[o + 8] = r.offsetZ;
                d[o + 9] = (r.showModel ? 1 : 0) | (r.isHidden ? 2 : 0);
                if (isAdvanced(r)) {
                    d[o + 10] = scaleX.getFloat(r); d[o + 11] = scaleY.getFloat(r); d[o + 12] = scaleZ.getFloat(r);
                }
            }
            computed++;
        } catch (Throwable t) {
            fail(t);
        }
    }

    private static void apply(ModelBase model, Pose p) throws IllegalAccessException {
        List<ModelRenderer> parts = model.boxList;
        float[] d = p.data;
        for (int i = 0, o = 0; i < p.parts; i++, o += PER_PART) {
            ModelRenderer r = parts.get(i);
            r.rotateAngleX = d[o]; r.rotateAngleY = d[o + 1]; r.rotateAngleZ = d[o + 2];
            r.rotationPointX = d[o + 3]; r.rotationPointY = d[o + 4]; r.rotationPointZ = d[o + 5];
            r.offsetX = d[o + 6]; r.offsetY = d[o + 7]; r.offsetZ = d[o + 8];
            int f = (int) d[o + 9];
            r.showModel = (f & 1) != 0;
            r.isHidden = (f & 2) != 0;
            if (isAdvanced(r)) {
                scaleX.setFloat(r, d[o + 10]); scaleY.setFloat(r, d[o + 11]); scaleZ.setFloat(r, d[o + 12]);
            }
        }
    }

    private static boolean isAdvanced(ModelRenderer r) {
        if (advanced == null && !reflectFailed) {
            try {
                advanced = Class.forName("net.ilexiconn.llibrary.client.model.tools.AdvancedModelRenderer");
                scaleX = advanced.getField("scaleX");
                scaleY = advanced.getField("scaleY");
                scaleZ = advanced.getField("scaleZ");
            } catch (Throwable t) {
                reflectFailed = true;
                advanced = null;
            }
        }
        return advanced != null && advanced.isInstance(r);
    }

    private static void fail(Throwable t) {
        broken = true;
        POSES.clear();
        LogManager.getLogger("Simplify").error("Simplify: reusing model poses went wrong; switched off until restart", t);
    }
}
