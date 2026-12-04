package com.simplify.client.cull;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;

/**
 * Where the camera really is, computed the same way vanilla's EntityRenderer.orientCamera places it:
 * the view entity's eye, pulled back 4 blocks in third person and clipped against blocks.
 * <p>
 * We deliberately do NOT use ActiveRenderInfo's camera position: it is a shared static that other mods can
 * overwrite in the middle of a frame (by calling updateRenderInfo while rendering their own views). In a large
 * modpack that put the culling camera somewhere else entirely, so almost everything was "hidden".
 * How far ActiveRenderInfo is from the real camera is kept for the F3 diagnostics.
 */
public final class CameraTracker {
    public static double x, y, z;
    /** Distance between ActiveRenderInfo's camera and ours, last frame. Large values mean another mod moved it. */
    public static double activeRenderInfoError;

    public static void update(Minecraft mc, float pt) {
        Entity e = mc.getRenderViewEntity();
        if (e == null || mc.world == null) {
            return;
        }
        double ex = e.prevPosX + (e.posX - e.prevPosX) * pt;
        double ey = e.prevPosY + (e.posY - e.prevPosY) * pt + e.getEyeHeight();
        double ez = e.prevPosZ + (e.posZ - e.prevPosZ) * pt;

        int view = mc.gameSettings.thirdPersonView;
        if (view > 0) {
            double dist = 4.0;
            float yaw = e.rotationYaw;
            float pitch = e.rotationPitch + (view == 2 ? 180f : 0f);
            double dx = -MathHelper.sin(yaw * 0.017453292F) * MathHelper.cos(pitch * 0.017453292F) * dist;
            double dz = MathHelper.cos(yaw * 0.017453292F) * MathHelper.cos(pitch * 0.017453292F) * dist;
            double dy = -MathHelper.sin(pitch * 0.017453292F) * dist;
            // Same 8 jittered rays vanilla uses to stop the camera at walls.
            for (int i = 0; i < 8; i++) {
                double fx = ((i & 1) * 2 - 1) * 0.1, fy = ((i >> 1 & 1) * 2 - 1) * 0.1, fz = ((i >> 2 & 1) * 2 - 1) * 0.1;
                RayTraceResult hit = mc.world.rayTraceBlocks(new Vec3d(ex + fx, ey + fy, ez + fz),
                        new Vec3d(ex - dx + fx + fz, ey - dy + fy, ez - dz + fz));
                if (hit != null) {
                    double d = hit.hitVec.distanceTo(new Vec3d(ex, ey, ez));
                    if (d < dist) {
                        dist = d;
                    }
                }
            }
            double scale = dist / 4.0;
            ex -= dx * scale;
            ey -= dy * scale;
            ez -= dz * scale;
        }
        x = ex;
        y = ey;
        z = ez;

        try {
            Vec3d ari = ActiveRenderInfo.projectViewFromEntity(e, pt);
            double ax = ari.x - ex, ay = ari.y - ey, az = ari.z - ez;
            activeRenderInfoError = Math.sqrt(ax * ax + ay * ay + az * az);
        } catch (Throwable t) {
            activeRenderInfoError = -1;
        }
    }

    private CameraTracker() {
    }
}
