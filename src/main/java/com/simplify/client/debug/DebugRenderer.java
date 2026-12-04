package com.simplify.client.debug;

import com.simplify.SimplifyConfig;
import net.minecraft.client.renderer.BufferBuilder;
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
 *   coloured by reason.</li>
 * </ul>
 */
public final class DebugRenderer {

    public enum Reason {
        OCCLUDED(1.0f, 0.2f, 0.2f),
        DENSITY(1.0f, 0.9f, 0.1f),
        DISTANCE(0.3f, 0.55f, 1.0f),
        LOD1(0.3f, 1.0f, 0.3f),
        LOD2(0.2f, 1.0f, 1.0f);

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
        SimplifyConfig.Debug cfg = SimplifyConfig.DEBUG;
        if (!cfg.cullBoxes || bb == null || count >= cfg.cullBoxesMax) {
            return;
        }
        if ((reason == Reason.LOD1 || reason == Reason.LOD2) && !cfg.cullBoxesShowLod) {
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
        boxes[o] = bb.minX;
        boxes[o + 1] = bb.minY;
        boxes[o + 2] = bb.minZ;
        boxes[o + 3] = bb.maxX;
        boxes[o + 4] = bb.maxY;
        boxes[o + 5] = bb.maxZ;
        reasons[count++] = reason;
    }

    public static void beginFrame() {
        count = 0;
    }

    /** RenderWorldLastEvent: draw this frame's boxes, then release wireframe before the hand if configured. */
    public static void onRenderWorldLast() {
        if (SimplifyConfig.DEBUG.cullBoxes && count > 0) {
            drawBoxes();
        }
        count = 0;
        if (wireframeActive && !SimplifyConfig.DEBUG.wireframeIncludeHand) {
            endWireframe();
        }
    }

    private static void drawBoxes() {
        double cx = TileEntityRendererDispatcher.staticPlayerX;
        double cy = TileEntityRendererDispatcher.staticPlayerY;
        double cz = TileEntityRendererDispatcher.staticPlayerZ;

        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ZERO);
        GlStateManager.disableDepth();
        GlStateManager.depthMask(false);
        GlStateManager.glLineWidth((float) SimplifyConfig.DEBUG.cullBoxLineWidth);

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

        GlStateManager.glLineWidth(wireframeActive ? (float) SimplifyConfig.DEBUG.wireframeLineWidth : 1.0f);
        GlStateManager.depthMask(true);
        GlStateManager.enableDepth();
        GlStateManager.disableBlend();
        GlStateManager.enableTexture2D();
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
