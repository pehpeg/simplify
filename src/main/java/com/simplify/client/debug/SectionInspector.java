package com.simplify.client.debug;

import com.simplify.SimplifyConfig;
import com.simplify.client.cull.FogTracker;
import com.simplify.client.cull.OcclusionCuller;
import com.simplify.client.cull.TerrainCuller;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.opengl.GL11;

import java.io.File;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Debug view of the cave culling, made to be readable from a screenshot or a video:
 * <ul>
 *   <li>a box around every section the renderer has in view, coloured by why it is drawn or not;</li>
 *   <li>a live check: sections being drawn that an exact line-of-sight test from where the camera is right now
 *   proves can't be seen ("MISSED") get a bright cyan box with a cross;</li>
 *   <li>an on-screen panel with the colour key, the counts, what the camera is in, and the full story of the
 *   section under the crosshair (and the ones right behind it);</li>
 *   <li>{@code /simplify dump}: all of that, for every section, in a text file, plus a screenshot.</li>
 * </ul>
 */
public final class SectionInspector {
    private SectionInspector() {
    }

    // status -> colour (box RGB) and chat colour code, label
    private static final int MISSED = 99;

    private static float[] rgb(int st) {
        switch (st) {
            case MISSED: return new float[]{0.1f, 1f, 1f};
            case OcclusionCuller.ST_VISIBLE: return new float[]{0.25f, 0.9f, 0.25f};
            case OcclusionCuller.ST_STALE: return new float[]{1f, 0.95f, 0.2f};
            case OcclusionCuller.ST_UNTESTED: return new float[]{1f, 0.6f, 0.1f};
            case OcclusionCuller.ST_HIDDEN_DRIFTED: return new float[]{1f, 0.45f, 0.45f};
            case OcclusionCuller.ST_FOG: return new float[]{0.6f, 0.6f, 0.6f};
            case OcclusionCuller.ST_FLOOD: return new float[]{0.3f, 0.45f, 1f};
            case OcclusionCuller.ST_MAP: return new float[]{0.65f, 0.3f, 1f};
            case OcclusionCuller.ST_RAYS: return new float[]{1f, 0.25f, 0.85f};
            default: return new float[]{1f, 1f, 1f};
        }
    }

    private static String code(int st) {
        switch (st) {
            case MISSED: return "§b§l";
            case OcclusionCuller.ST_VISIBLE: return "§a";
            case OcclusionCuller.ST_STALE: return "§e";
            case OcclusionCuller.ST_UNTESTED: return "§6";
            case OcclusionCuller.ST_HIDDEN_DRIFTED: return "§c";
            case OcclusionCuller.ST_FOG: return "§7";
            case OcclusionCuller.ST_FLOOD: return "§9";
            case OcclusionCuller.ST_MAP: return "§5";
            case OcclusionCuller.ST_RAYS: return "§d";
            default: return "§f";
        }
    }

    private static String label(int st) {
        switch (st) {
            case MISSED: return "DRAWN BUT CAN'T BE SEEN (missed)";
            case OcclusionCuller.ST_VISIBLE: return "drawn: tested visible from here";
            case OcclusionCuller.ST_STALE: return "drawn: visible earlier, re-check due";
            case OcclusionCuller.ST_UNTESTED: return "drawn: not tested yet";
            case OcclusionCuller.ST_HIDDEN_DRIFTED: return "drawn: was hidden, you moved too far";
            case OcclusionCuller.ST_NOCAM: return "drawn: no culling camera";
            case OcclusionCuller.ST_FOG: return "culled: in the fog";
            case OcclusionCuller.ST_FLOOD: return "culled: flood fill (sealed off)";
            case OcclusionCuller.ST_MAP: return "culled: depth map";
            case OcclusionCuller.ST_RAYS: return "culled: line-of-sight rays";
            default: return "?";
        }
    }

    private static final int[] ORDER = {MISSED, OcclusionCuller.ST_VISIBLE, OcclusionCuller.ST_STALE, OcclusionCuller.ST_UNTESTED,
            OcclusionCuller.ST_HIDDEN_DRIFTED, OcclusionCuller.ST_NOCAM, OcclusionCuller.ST_RAYS, OcclusionCuller.ST_MAP,
            OcclusionCuller.ST_FLOOD, OcclusionCuller.ST_FOG};

    public static boolean active() {
        return SimplifyConfig.enabled && (SimplifyConfig.DEBUG.cullBoxes || SimplifyConfig.DEBUG.wireframe);
    }

    // ------------------------------------------------------------------ live exact check (own thread)

    private static volatile LongOpenHashSet missed = new LongOpenHashSet();
    private static volatile long[] auditedKeys = new long[0];
    private static volatile float auditMs;
    private static volatile long auditAt;
    private static Thread auditThread;

    private static synchronized void ensureAudit() {
        if (auditThread != null && auditThread.isAlive()) {
            return;
        }
        auditThread = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(150);
                    Minecraft mc = Minecraft.getMinecraft();
                    if (!active() || mc.world == null) {
                        missed = new LongOpenHashSet();
                        Thread.sleep(500);
                        continue;
                    }
                    long t0 = System.nanoTime();
                    long[] keys = TerrainCuller.lastKeys();
                    LongSet skipped = TerrainCuller.lastSkipped();
                    LongOpenHashSet m = new LongOpenHashSet();
                    OcclusionCuller occ = OcclusionCuller.INSTANCE;
                    for (long k : keys) {
                        if (!skipped.contains(k) && occ.exactHidden(mc.world, k)) {
                            m.add(k);
                        }
                    }
                    missed = m;
                    auditedKeys = keys;
                    auditMs = (System.nanoTime() - t0) / 1e6f;
                    auditAt = System.nanoTime();
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable t) {
                    // the world changed under us: try again next round
                }
            }
        }, "Simplify Inspector");
        auditThread.setDaemon(true);
        auditThread.setPriority(Thread.MIN_PRIORITY);
        auditThread.start();
    }

    private static int statusOf(long key, LongSet skipped, StringBuilder why) {
        int st = OcclusionCuller.INSTANCE.explain(key, why);
        if (!OcclusionCuller.isCulledStatus(st) && skipped.contains(key)) {
            st = OcclusionCuller.ST_RAYS; // skipped by the list (decided a moment ago)
        }
        if (!skipped.contains(key) && missed.contains(key)) {
            if (why != null) {
                why.append(" | EXACT CHECK FROM HERE: CAN'T BE SEEN");
            }
            return MISSED;
        }
        return st;
    }

    // ------------------------------------------------------------------ boxes

    /** Called from DebugRenderer with GL already set up for lines (no depth, blend on); positions relative to camera. */
    static void drawBoxes(double cx, double cy, double cz) {
        ensureAudit();
        long[] keys = TerrainCuller.lastKeys();
        LongSet skipped = TerrainCuller.lastSkipped();
        boolean showDrawn = SimplifyConfig.DEBUG.inspectorShowDrawn;
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
        List<double[]> crosses = new ArrayList<>();
        for (long k : keys) {
            int st = statusOf(k, skipped, null);
            boolean culled = OcclusionCuller.isCulledStatus(st);
            if (!culled && st != MISSED && !showDrawn) {
                continue;
            }
            float[] c = rgb(st);
            float a = st == MISSED ? 1f : culled ? 0.8f : 0.35f;
            double in = st == MISSED ? 0.3 : culled ? 0.15 : 0.6;
            double x0 = TerrainCuller.centerX(k) - 8 + in - cx, y0 = TerrainCuller.centerY(k) - 8 + in - cy, z0 = TerrainCuller.centerZ(k) - 8 + in - cz;
            double x1 = x0 + 16 - 2 * in, y1 = y0 + 16 - 2 * in, z1 = z0 + 16 - 2 * in;
            box(buf, x0, y0, z0, x1, y1, z1, c, a);
            if (st == MISSED) {
                crosses.add(new double[]{x0, y0, z0, x1, y1, z1});
            }
        }
        for (double[] b : crosses) {
            float[] c = rgb(MISSED);
            line(buf, b[0], b[1], b[2], b[3], b[4], b[5], c, 1f);
            line(buf, b[3], b[1], b[2], b[0], b[4], b[5], c, 1f);
            line(buf, b[0], b[1], b[5], b[3], b[4], b[2], c, 1f);
            line(buf, b[3], b[1], b[5], b[0], b[4], b[2], c, 1f);
        }
        tess.draw();
    }

    private static void box(BufferBuilder b, double x0, double y0, double z0, double x1, double y1, double z1, float[] c, float a) {
        line(b, x0, y0, z0, x1, y0, z0, c, a);
        line(b, x1, y0, z0, x1, y0, z1, c, a);
        line(b, x1, y0, z1, x0, y0, z1, c, a);
        line(b, x0, y0, z1, x0, y0, z0, c, a);
        line(b, x0, y1, z0, x1, y1, z0, c, a);
        line(b, x1, y1, z0, x1, y1, z1, c, a);
        line(b, x1, y1, z1, x0, y1, z1, c, a);
        line(b, x0, y1, z1, x0, y1, z0, c, a);
        line(b, x0, y0, z0, x0, y1, z0, c, a);
        line(b, x1, y0, z0, x1, y1, z0, c, a);
        line(b, x1, y0, z1, x1, y1, z1, c, a);
        line(b, x0, y0, z1, x0, y1, z1, c, a);
    }

    private static void line(BufferBuilder b, double x0, double y0, double z0, double x1, double y1, double z1, float[] c, float a) {
        b.pos(x0, y0, z0).color(c[0], c[1], c[2], a).endVertex();
        b.pos(x1, y1, z1).color(c[0], c[1], c[2], a).endVertex();
    }

    // ------------------------------------------------------------------ panel

    private static String blockName(Minecraft mc, BlockPos p) {
        IBlockState s = mc.world.getBlockState(p);
        String n = String.valueOf(s.getBlock().getRegistryName());
        if (n.startsWith("minecraft:")) {
            n = n.substring(10);
        }
        boolean opq = com.simplify.client.cull.OpacityCache.isOpaque(mc.world, p.getX(), p.getY(), p.getZ());
        return n + (opq ? " (blocks sight)" : "");
    }

    /** Everything worth knowing about what the camera sees right now. */
    public static List<String> lines(Minecraft mc, boolean full) {
        List<String> out = new ArrayList<>();
        if (mc.world == null || mc.getRenderViewEntity() == null) {
            return out;
        }
        ensureAudit();
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        long[] keys = TerrainCuller.lastKeys();
        LongSet skipped = TerrainCuller.lastSkipped();
        int[] counts = new int[100];
        for (long k : keys) {
            counts[statusOf(k, skipped, null)]++;
        }
        out.add(String.format("§6Simplify inspector§r  %d sections in view, %d drawn, %d culled", keys.length,
                keys.length - skipped.size(), skipped.size()));
        for (int st : ORDER) {
            if (counts[st] > 0 || st == MISSED) {
                out.add(code(st) + "■ " + label(st) + ": " + counts[st] + "§r");
            }
        }
        out.add(String.format("§7exact check of drawn sections: %.0f ms, %.1f s ago§r", auditMs,
                auditAt == 0 ? -1 : (System.nanoTime() - auditAt) / 1e9));

        // the camera
        Entity e = mc.getRenderViewEntity();
        double cx = occ.camX(), cy = occ.camY(), cz = occ.camZ();
        BlockPos camPos = new BlockPos(Math.floor(cx), Math.floor(cy), Math.floor(cz));
        out.add(String.format("camera %.2f %.2f %.2f in: %s%s", cx, cy, cz, blockName(mc, camPos),
                occ.cameraInSolid() ? " §c[culling sees through the block you're in]§r" : ""));
        out.add(String.format("player feet %.2f %.2f %.2f on: %s | onGround %s sneaking %s %s%s, moving %.1f b/s", e.posX, e.posY, e.posZ,
                blockName(mc, new BlockPos(e.posX, e.posY - 0.2, e.posZ)), e.onGround, e.isSneaking(),
                mc.gameSettings.thirdPersonView == 0 ? "1st person" : "3rd person",
                e.isRiding() ? ", riding" : "", occ.speed()));
        if (FogTracker.active()) {
            out.add(String.format("fog culling past %.0f blocks", FogTracker.terrainCutoff));
        }

        // what the crosshair points at, and the sections right behind it
        Vec3d eye = new Vec3d(cx, cy, cz);
        Vec3d look = e.getLook(1f);
        if (mc.gameSettings.thirdPersonView == 2) {
            look = look.scale(-1);
        }
        RayTraceResult hit = mc.world.rayTraceBlocks(eye, eye.add(look.scale(256)), false, true, false);
        double hitDist = hit != null && hit.hitVec != null ? hit.hitVec.distanceTo(eye) : 256;
        out.add(hit != null && hit.getBlockPos() != null
                ? String.format("crosshair: %s at %d %d %d, %.0f blocks", blockName(mc, hit.getBlockPos()), hit.getBlockPos().getX(),
                hit.getBlockPos().getY(), hit.getBlockPos().getZ(), hitDist)
                : "crosshair: nothing within 256 blocks");
        // sections along the crosshair ray, starting at the hit: the one you look at, then behind it
        long last = Long.MIN_VALUE;
        int shown = 0;
        for (double t = Math.max(0, hitDist - 0.5); t < 256 && shown < (full ? 4 : 3); t += 1) {
            int bx = (int) Math.floor(cx + look.x * t), by = (int) Math.floor(cy + look.y * t), bz = (int) Math.floor(cz + look.z * t);
            if (by < 0 || by > 255) {
                break;
            }
            long k = TerrainCuller.pack(bx >> 4, by >> 4, bz >> 4);
            if (k == last) {
                continue;
            }
            last = k;
            boolean inList = false;
            for (long kk : keys) {
                if (kk == k) {
                    inList = true;
                    break;
                }
            }
            StringBuilder why = new StringBuilder();
            int st = statusOf(k, skipped, why);
            out.add((shown == 0 ? "▶ looked at: " : "  behind it: ") + code(st) + (inList ? label(st) : "not in the renderer's list (renderer culled it / empty)") + "§r");
            if (full || shown == 0) {
                out.add("   §7" + why + "§r");
            }
            shown++;
        }
        return out;
    }

    /** The on-screen panel (when cull boxes or wireframe are on), so it's in every screenshot/video even without F3. */
    public static void renderPanel() {
        Minecraft mc = Minecraft.getMinecraft();
        if (!active() || !SimplifyConfig.DEBUG.inspectorPanel || mc.gameSettings.showDebugInfo || mc.world == null) {
            return;
        }
        List<String> ls = lines(mc, false);
        FontRenderer fr = mc.fontRenderer;
        ScaledResolution sr = new ScaledResolution(mc);
        int w = 0;
        for (String l : ls) {
            w = Math.max(w, fr.getStringWidth(l));
        }
        int x = sr.getScaledWidth() - w - 4, y = 4;
        net.minecraft.client.gui.Gui.drawRect(x - 3, y - 3, x + w + 3, y + ls.size() * 10 + 1, 0x90000000);
        for (String l : ls) {
            fr.drawStringWithShadow(l, x, y, 0xFFFFFF);
            y += 10;
        }
    }

    // ------------------------------------------------------------------ dump

    public static String dump(Minecraft mc) {
        try {
            File dir = new File(mc.gameDir, "simplify-debug");
            dir.mkdirs();
            String stamp = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss").format(new Date());
            File f = new File(dir, "dump-" + stamp + ".txt");
            try (PrintWriter pw = new PrintWriter(f, "UTF-8")) {
                pw.println("Simplify debug dump " + stamp);
                for (String l : lines(mc, true)) {
                    pw.println(l.replaceAll("§.", ""));
                }
                pw.println();
                pw.println("== F3 (Simplify part)");
                for (String l : com.simplify.client.SimplifyClient.simplifyF3Lines()) {
                    pw.println(l.replaceAll("§.", ""));
                }
                pw.println();
                pw.println("== config (occlusion)");
                for (java.lang.reflect.Field fl : SimplifyConfig.Occlusion.class.getFields()) {
                    pw.println(fl.getName() + " = " + fl.get(SimplifyConfig.OCCLUSION));
                }
                pw.println();
                pw.println("== every section in the renderer's list");
                long[] keys = TerrainCuller.lastKeys();
                LongSet skipped = TerrainCuller.lastSkipped();
                for (long k : keys) {
                    StringBuilder why = new StringBuilder();
                    int st = statusOf(k, skipped, why);
                    pw.println(label(st) + " :: " + why);
                }
            }
            String shot = "dump-" + stamp + ".png";
            net.minecraft.util.ScreenShotHelper.saveScreenshot(dir, shot, mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return "failed: " + t;
        }
    }
}
