package com.simplify.client.cull;

import com.simplify.SimplifyConfig;

/**
 * Fog culling: underwater, in lava, when blind (or any mod's thick fog) everything past a certain distance is pure fog
 * colour - not one pixel of it differs from empty fog. Those sections aren't drawn.
 *
 * <p>Values come from the game's own fog calls for the terrain pass (whatever vanilla, Forge's fog event or other
 * mods set). Distance is measured the way OpenGL fog measures it (along the view direction), from the nearest corner.
 */
public final class FogTracker {
    private FogTracker() {
    }

    // what was last set through GlStateManager
    public static int mode = 0x2601; // GL_LINEAR
    public static float density = 1, start = 0, end = 1000;

    /** Distance (along the view) past which terrain is completely fogged; <= 0: no fog culling. */
    public static volatile float terrainCutoff = -1;
    /** View direction of the frame the list is built for. */
    public static volatile double lookX, lookY, lookZ = 1;
    private static double listLookX, listLookY, listLookZ;
    private static float listCutoff = -1;

    private static final double LN255 = Math.log(255);

    /** End of the terrain fog setup: work out the cut-off distance. */
    public static void terrainFogSet(float renderDistanceBlocks) {
        float c;
        if (mode == 0x0800) { // GL_EXP
            c = density > 1e-4f ? (float) (LN255 / density) : -1;
        } else if (mode == 0x0801) { // GL_EXP2
            c = density > 1e-4f ? (float) (Math.sqrt(LN255) / density) : -1;
        } else { // linear: only when much shorter than the render distance (blindness, mods); normal fog is the render distance
            c = end < renderDistanceBlocks * 0.8f ? end : -1;
        }
        if (c > 0) {
            c += 2; // margin
        }
        terrainCutoff = c;
    }

    public static boolean active() {
        return terrainCutoff > 0 && SimplifyConfig.OCCLUSION.fogCulling;
    }

    /** Section key fully inside the fog? */
    public static boolean fogged(long key, double cx, double cy, double cz) {
        float c = terrainCutoff;
        if (c <= 0 || !SimplifyConfig.OCCLUSION.fogCulling) {
            return false;
        }
        double x0 = TerrainCuller.centerX(key) - 8 - cx, y0 = TerrainCuller.centerY(key) - 8 - cy, z0 = TerrainCuller.centerZ(key) - 8 - cz;
        double lx = lookX, ly = lookY, lz = lookZ;
        // nearest corner along the view direction
        double d = (lx >= 0 ? x0 : x0 + 16) * lx + (ly >= 0 ? y0 : y0 + 16) * ly + (lz >= 0 ? z0 : z0 + 16) * lz;
        return d > c;
    }

    /** Called when a list is built: remember what it was built with. True if the lists must be redone now. */
    public static boolean needsRebuild() {
        float c = SimplifyConfig.OCCLUSION.fogCulling ? terrainCutoff : -1;
        boolean changed = (c > 0) != (listCutoff > 0) || (c > 0 && Math.abs(c - listCutoff) > 0.5f);
        if (!changed && c > 0) {
            double dot = lookX * listLookX + lookY * listLookY + lookZ * listLookZ;
            changed = dot < 0.9998; // turned more than ~1 degree
        }
        if (changed) {
            listCutoff = c;
            listLookX = lookX;
            listLookY = lookY;
            listLookZ = lookZ;
        }
        return changed;
    }
}
