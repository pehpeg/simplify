package com.simplify.client.debug;

import com.simplify.SimplifyConfig;
import com.simplify.client.cull.OcclusionCuller;
import com.simplify.client.cull.TerrainCuller;
import com.simplify.client.particle.ParticleCuller;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.math.AxisAlignedBB;
import org.lwjgl.opengl.GL11;

/**
 * Developer visualisation:
 * <ul>
 *   <li><b>Wireframe mode</b>: the whole world pass (terrain from Relictium, entities, particles, sky) is drawn
 *   with glPolygonMode(GL_LINE), so you can see what geometry is actually submitted. Culled objects simply
 *   aren't there.</li>
 *   <li><b>Cull boxes</b>: outlines, visible through walls, of everything Simplify culled or simplified this frame,
 *   coloured by reason: red = occluded, yellow = density, blue = distance, green/cyan = LOD1/LOD2,
 *   magenta = hidden cave/terrain section, orange = hidden particle cell.</li>
 *   <li>A white marker at the culling camera while culling is frozen.</li>
 * </ul>
 */
public final class DebugRenderer {

    public enum Reason {
        OCCLUDED(1.0f, 0.2f, 0.2f),
        DENSITY(1.0f, 0.9f, 0.1f),
        DISTANCE(0.3f, 0.55f, 1.0f),
        LOD1(0.3f, 1.0f, 0.3f),
        LOD2(0.2f, 1.0f, 1.0f),
        LOD3(0.65f, 0.3f, 1.0f),
        TERRAIN(1.0f, 0.3f, 1.0f),
        PARTICLE(1.0f, 0.55f, 0.1f),
        CAMERA(1.0f, 1.0f, 1.0f);

        final float r, g, b;

        Reason(float r, float g, float b) {
            this.r = r;
            this.g = g;
            this.b = b;
        }
    }

    private static double[] boxes = new double[6 * 256];
    private static Reason[] reasons = new Reason[256];
    private static int count;
    private static boolean wireframeActive;

    // ------------------------------------------------------------------ cull boxes

    public static void record(AxisAlignedBB bb, Reason reason) {
        if (bb == null || !SimplifyConfig.DEBUG.cullBoxes) {
            return;
        }
        record(bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ, reason);
    }

    private static void recordAll(double[] b, Reason reason) {
        for (int i = 0; i + 5 < b.length; i += 6) {
            record(b[i], b[i + 1], b[i + 2], b[i + 3], b[i + 4], b[i + 5], reason);
        }
    }

    private static void record(double x0, double y0, double z0, double x1, double y1, double z1, Reason reason) {
        SimplifyConfig.Debug cfg = SimplifyConfig.DEBUG;
        if (count >= cfg.cullBoxesMax && reason != Reason.CAMERA) {
            return;
        }
        if ((reason == Reason.LOD1 || reason == Reason.LOD2 || reason == Reason.LOD3) && !cfg.cullBoxesShowLod) {
            return;
        }
        if (count == reasons.length) {
            int n = reasons.length * 2;
            double[] nb = new double[n * 6];
            System.arraycopy(boxes, 0, nb, 0, boxes.length);
            boxes = nb;
            Reason[] nr = new Reason[n];
            System.arraycopy(reasons, 0, nr, 0, reasons.length);
            reasons = nr;
        }
        int o = count * 6;
        boxes[o] = x0;
        boxes[o + 1] = y0;
        boxes[o + 2] = z0;
        boxes[o + 3] = x1;
        boxes[o + 4] = y1;
        boxes[o + 5] = z1;
        reasons[count++] = reason;
    }

    public static void beginFrame() {
        count = 0;
    }

    /** RenderWorldLastEvent: draw this frame's boxes, then release wireframe before the hand if configured. */
    public static void onRenderWorldLast() {
        boolean terrain = false;
        boolean inspector = SectionInspector.active();
        if (SimplifyConfig.DEBUG.cullBoxes) {
            terrain = !inspector && TerrainCuller.skippedBoxes().length > 0;
            recordAll(ParticleCuller.hiddenCellBoxes(), Reason.PARTICLE);
        }
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        if (occ.isFrozen()) {
            double x = occ.camX(), y = occ.camY(), z = occ.camZ();
            record(x - 0.25, y - 0.25, z - 0.25, x + 0.25, y + 0.25, z + 0.25, Reason.CAMERA);
        }
        if (count > 0 || terrain || inspector) {
            drawBoxes(terrain, inspector);
        }
        count = 0;
        if (wireframeActive && !SimplifyConfig.DEBUG.wireframeIncludeHand) {
            endWireframe();
        }
    }

    // Culled terrain boxes: thousands of them, but they only change when the lists are rebuilt. Compiled once into
    // a display list (relative to where the camera was then) and replayed, instead of re-sent every frame.
    private static int terrainList = -1;
    private static double[] terrainListSource;
    private static double listX, listY, listZ;

    private static void drawTerrainBoxes(double cx, double cy, double cz) {
        double[] src = TerrainCuller.skippedBoxes();
        if (src != terrainListSource || terrainList < 0) {
            if (terrainList < 0) {
                terrainList = GLAllocation.generateDisplayLists(1);
            }
            terrainListSource = src;
            listX = cx;
            listY = cy;
            listZ = cz;
            GlStateManager.glNewList(terrainList, GL11.GL_COMPILE);
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
            Reason r = Reason.TERRAIN;
            for (int o = 0; o + 5 < src.length; o += 6) {
                edges(buf, src[o] - cx, src[o + 1] - cy, src[o + 2] - cz, src[o + 3] - cx, src[o + 4] - cy, src[o + 5] - cz, r.r, r.g, r.b);
            }
            tess.draw();
            GlStateManager.glEndList();
        }
        GlStateManager.pushMatrix();
        GlStateManager.translate(listX - cx, listY - cy, listZ - cz);
        GlStateManager.callList(terrainList);
        GlStateManager.popMatrix();
    }

    private static void drawBoxes(boolean terrain, boolean inspector) {
        double cx = TileEntityRendererDispatcher.staticPlayerX;
        double cy = TileEntityRendererDispatcher.staticPlayerY;
        double cz = TileEntityRendererDispatcher.staticPlayerZ;

        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        boolean fog = GL11.glIsEnabled(GL11.GL_FOG);
        GlStateManager.disableFog(); // boxes must stay visible in fog (they're a debug view, not scenery)
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ZERO);
        GlStateManager.disableDepth();
        GlStateManager.depthMask(false);
        GlStateManager.glLineWidth((float) SimplifyConfig.DEBUG.cullBoxLineWidth);

        if (terrain) {
            drawTerrainBoxes(cx, cy, cz);
        }
        if (inspector) {
            boolean wasLine = wireframeActive;
            if (wasLine) {
                GlStateManager.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_FILL);
            }
            SectionInspector.drawBoxes(cx, cy, cz);
            if (wasLine) {
                GlStateManager.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_LINE);
            }
        }
        if (count > 0) {
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
            for (int i = 0; i < count; i++) {
                int o = i * 6;
                Reason r = reasons[i];
                edges(buf, boxes[o] - cx, boxes[o + 1] - cy, boxes[o + 2] - cz,
                        boxes[o + 3] - cx, boxes[o + 4] - cy, boxes[o + 5] - cz, r.r, r.g, r.b);
            }
            tess.draw();
        }

        GlStateManager.glLineWidth(wireframeActive ? (float) SimplifyConfig.DEBUG.wireframeLineWidth : 1.0f);
        GlStateManager.depthMask(true);
        GlStateManager.enableDepth();
        GlStateManager.disableBlend();
        GlStateManager.enableTexture2D();
        if (fog) {
            GlStateManager.enableFog();
        }
    }

    private static void edges(BufferBuilder b, double x0, double y0, double z0, double x1, double y1, double z1,
                              float r, float g, float bl) {
        float a = 0.9f;
        // bottom
        line(b, x0, y0, z0, x1, y0, z0, r, g, bl, a);
        line(b, x1, y0, z0, x1, y0, z1, r, g, bl, a);
        line(b, x1, y0, z1, x0, y0, z1, r, g, bl, a);
        line(b, x0, y0, z1, x0, y0, z0, r, g, bl, a);
        // top
        line(b, x0, y1, z0, x1, y1, z0, r, g, bl, a);
        line(b, x1, y1, z0, x1, y1, z1, r, g, bl, a);
        line(b, x1, y1, z1, x0, y1, z1, r, g, bl, a);
        line(b, x0, y1, z1, x0, y1, z0, r, g, bl, a);
        // verticals
        line(b, x0, y0, z0, x0, y1, z0, r, g, bl, a);
        line(b, x1, y0, z0, x1, y1, z0, r, g, bl, a);
        line(b, x1, y0, z1, x1, y1, z1, r, g, bl, a);
        line(b, x0, y0, z1, x0, y1, z1, r, g, bl, a);
    }

    private static void line(BufferBuilder b, double x0, double y0, double z0, double x1, double y1, double z1,
                             float r, float g, float bl, float a) {
        b.pos(x0, y0, z0).color(r, g, bl, a).endVertex();
        b.pos(x1, y1, z1).color(r, g, bl, a).endVertex();
    }

    // ------------------------------------------------------------------ wireframe

    /** EntityRenderer.renderWorldPass HEAD. */
    public static void beginWireframe() {
        if (!SimplifyConfig.DEBUG.wireframe) {
            return;
        }
        GlStateManager.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_LINE);
        GlStateManager.glLineWidth((float) SimplifyConfig.DEBUG.wireframeLineWidth);
        wireframeActive = true;
    }

    /** EntityRenderer.renderWorldPass RETURN (and before the hand if it's excluded). */
    public static void endWireframe() {
        if (!wireframeActive) {
            return;
        }
        GlStateManager.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_FILL);
        GlStateManager.glLineWidth(1.0f);
        wireframeActive = false;
    }

    private DebugRenderer() {
    }
}
