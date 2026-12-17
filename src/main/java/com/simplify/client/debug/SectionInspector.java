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
            case OcclusionCuller.ST_OUTSIDE: return new float[]{0.35f, 0.35f, 0.35f};
            case OcclusionCuller.ST_VIEW: return new float[]{0.2f, 0.75f, 0.7f};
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
            case OcclusionCuller.ST_OUTSIDE: return "§8";
            case OcclusionCuller.ST_VIEW: return "§3";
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
            case OcclusionCuller.ST_FOG: return "hidden: in the fog";
            case OcclusionCuller.ST_FLOOD: return "hidden: sealed off (flood fill)";
            case OcclusionCuller.ST_MAP: return "hidden: behind something (depth map)";
            case OcclusionCuller.ST_RAYS: return "hidden: behind something (ray check)";
            case OcclusionCuller.ST_OUTSIDE: return "not drawn: outside the frozen camera's view";
            case OcclusionCuller.ST_VIEW: return "hidden: only visible from off screen";
            default: return "?";
        }
    }

    private static final int[] ORDER = {MISSED, OcclusionCuller.ST_VISIBLE, OcclusionCuller.ST_STALE, OcclusionCuller.ST_UNTESTED,
            OcclusionCuller.ST_HIDDEN_DRIFTED, OcclusionCuller.ST_NOCAM, OcclusionCuller.ST_RAYS, OcclusionCuller.ST_MAP,
            OcclusionCuller.ST_FLOOD, OcclusionCuller.ST_VIEW, OcclusionCuller.ST_FOG, OcclusionCuller.ST_OUTSIDE};

    public static boolean active() {
        return SimplifyConfig.enabled && (SimplifyConfig.DEBUG.cullBoxes || SimplifyConfig.DEBUG.wireframe
                || OcclusionCuller.INSTANCE.isFrozen());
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
                    long[] keys = viewKeys();
                    LongSet skipped = viewSkipped();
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

    // ------------------------------------------------------------------ frozen camera: its own view cone

    private static long[] frozenKeys = new long[0];
    private static LongOpenHashSet frozenSkipped = new LongOpenHashSet();
    private static long frozenBuiltAt;
    private static long[] frozenSource;

    private static boolean frozen() {
        return OcclusionCuller.INSTANCE.isFrozen();
    }

    /** Sections to show: what the renderer has in view, or - frozen - the sections inside the frozen camera's view cone. */
    static long[] viewKeys() {
        if (!frozen()) {
            return TerrainCuller.lastKeys();
        }
        rebuildFrozen();
        return frozenKeys;
    }

    static LongSet viewSkipped() {
        if (!frozen()) {
            return TerrainCuller.lastSkipped();
        }
        rebuildFrozen();
        return frozenSkipped;
    }

    private static synchronized void rebuildFrozen() {
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        long[] src = occ.sectionKeys();
        long now = System.nanoTime();
        if (src == frozenSource && now - frozenBuiltAt < 250_000_000L) {
            return;
        }
        frozenSource = src;
        frozenBuiltAt = now;
        if (src == null) {
            frozenKeys = new long[0];
            frozenSkipped = new LongOpenHashSet();
            return;
        }
        double[] f = frozenBasis();
        it.unimi.dsi.fastutil.longs.LongArrayList in = new it.unimi.dsi.fastutil.longs.LongArrayList();
        LongOpenHashSet sk = new LongOpenHashSet();
        for (long k : src) {
            if (inFrozenCone(k, f)) {
                in.add(k);
                if (OcclusionCuller.isCulledStatus(occ.explain(k, null))) {
                    sk.add(k);
                }
            }
        }
        frozenKeys = in.toLongArray();
        frozenSkipped = sk;
    }

    /** {cx,cy,cz, fx,fy,fz, rx,ry,rz, ux,uy,uz, tanH, tanV} of the frozen camera. */
    static double[] frozenBasis() {
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        double fx = occ.frozenLookX, fy = occ.frozenLookY, fz = occ.frozenLookZ;
        double fl = Math.sqrt(fx * fx + fy * fy + fz * fz);
        fx /= fl;
        fy /= fl;
        fz /= fl;
        double rx = -fz, ry = 0, rz = fx;
        double rl = Math.sqrt(rx * rx + rz * rz);
        if (rl < 1e-4) {
            rx = 1;
            rz = 0;
            rl = 1;
        }
        rx /= rl;
        rz /= rl;
        double ux = ry * fz - rz * fy, uy = rz * fx - rx * fz, uz = rx * fy - ry * fx;
        double tanV = Math.tan(Math.toRadians(occ.frozenFov) / 2), tanH = tanV * occ.frozenAspect;
        return new double[]{occ.camX(), occ.camY(), occ.camZ(), fx, fy, fz, rx, ry, rz, ux, uy, uz, tanH, tanV};
    }

    private static boolean inFrozenCone(long k, double[] b) {
        double x0 = TerrainCuller.centerX(k) - 8 - b[0], y0 = TerrainCuller.centerY(k) - 8 - b[1], z0 = TerrainCuller.centerZ(k) - 8 - b[2];
        double tanH = b[12] * 1.1 + 0.02, tanV = b[13] * 1.1 + 0.02; // a little wider (FOV changes when sprinting)
        boolean o0 = true, o1 = true, o2 = true, o3 = true, o4 = true;
        for (int c = 0; c < 8; c++) {
            double px = x0 + ((c & 1) * 16), py = y0 + ((c >> 1 & 1) * 16), pz = z0 + ((c >> 2 & 1) * 16);
            double f = px * b[3] + py * b[4] + pz * b[5], r = px * b[6] + py * b[7] + pz * b[8], u = px * b[9] + py * b[10] + pz * b[11];
            o0 &= f <= 0;
            o1 &= r > tanH * f;
            o2 &= -r > tanH * f;
            o3 &= u > tanV * f;
            o4 &= -u > tanV * f;
        }
        return !(o0 || o1 || o2 || o3 || o4);
    }

    /** The frozen camera's view cone as lines (relative to the render camera). */
    static void drawFrozenCone(BufferBuilder buf, double cx, double cy, double cz) {
        double[] b = frozenBasis();
        double[] o = {b[0] - cx, b[1] - cy, b[2] - cz};
        float[] yel = {1f, 0.9f, 0.2f};
        double[] dists = SimplifyConfig.DEBUG.inspectorDetailed ? new double[]{4, 16, 48, 96} : new double[]{96};
        double[][] q = null;
        for (double d : dists) {
            q = new double[4][3];
            for (int i = 0; i < 4; i++) {
                double sr = (i == 0 || i == 3) ? -1 : 1, su = i < 2 ? -1 : 1;
                for (int a = 0; a < 3; a++) {
                    q[i][a] = o[a] + d * (b[3 + a] + sr * b[12] * b[6 + a] + su * b[13] * b[9 + a]);
                }
            }
            float al = d == 96 ? 1f : 0.6f;
            for (int i = 0; i < 4; i++) {
                double[] p = q[i], n = q[(i + 1) & 3];
                line(buf, p[0], p[1], p[2], n[0], n[1], n[2], yel, al);
            }
        }
        for (int i = 0; i < 4; i++) {
            line(buf, o[0], o[1], o[2], q[i][0], q[i][1], q[i][2], yel, 0.9f);
        }
        line(buf, o[0], o[1], o[2], o[0] + b[3] * 96, o[1] + b[4] * 96, o[2] + b[5] * 96, new float[]{1f, 1f, 1f}, 1f);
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
        long[] keys = viewKeys();
        LongSet skipped = viewSkipped();
        boolean showDrawn = SimplifyConfig.DEBUG.inspectorShowDrawn;
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
        List<double[]> crosses = new ArrayList<>();
        boolean detailed = SimplifyConfig.DEBUG.inspectorDetailed;
        long looked = lookedAt(Minecraft.getMinecraft());
        for (long k : keys) {
            int st = statusOf(k, skipped, null);
            boolean culled = OcclusionCuller.isCulledStatus(st);
            if (!culled && st != MISSED && !showDrawn) {
                continue;
            }
            if (!detailed && culled && k != looked) {
                continue; // simple view: hidden sections aren't drawn, so they get no box either
            }
            float[] c = rgb(st);
            if (!detailed && !culled && st != MISSED) {
                c = new float[]{0.3f, 1f, 0.3f}; // simple view: every drawn section the same green
            }
            float a = st == MISSED ? 1f : culled ? 0.8f : 0.35f;
            double in = st == MISSED ? 0.3 : culled ? 0.15 : 0.6;
            double x0 = TerrainCuller.centerX(k) - 8 + in - cx, y0 = TerrainCuller.centerY(k) - 8 + in - cy, z0 = TerrainCuller.centerZ(k) - 8 + in - cz;
            double x1 = x0 + 16 - 2 * in, y1 = y0 + 16 - 2 * in, z1 = z0 + 16 - 2 * in;
            if (k == looked) {
                // the section under the crosshair: bright white, slightly larger
                box(buf, x0 - 0.2, y0 - 0.2, z0 - 0.2, x1 + 0.2, y1 + 0.2, z1 + 0.2, new float[]{1f, 1f, 1f}, 1f);
            }
            box(buf, x0, y0, z0, x1, y1, z1, c, a);
            if (st == MISSED) {
                crosses.add(new double[]{x0, y0, z0, x1, y1, z1});
            }
        }
        if (frozen()) {
            drawFrozenCone(buf, cx, cy, cz);
            // how the frozen camera sees each green section: a thin line to the point a clear line of sight reached
            if (SimplifyConfig.DEBUG.inspectorSightLines) {
                OcclusionCuller occ = OcclusionCuller.INSTANCE;
                double ox = occ.camX() - cx, oy = occ.camY() - cy, oz = occ.camZ() - cz;
                float[] g = {0.4f, 1f, 0.4f};
                for (long k : keys) {
                    if (skipped.contains(k) || !detailed && k != looked) {
                        continue; // simple view: only the sight line of the section under the crosshair
                    }
                    float[] wt = occ.witness(k);
                    if (wt != null && wt[3] == 0) {
                        line(buf, ox, oy, oz, wt[0] - cx, wt[1] - cy, wt[2] - cz, g, 0.55f);
                    }
                }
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

    /** What the line of sight to a visible section passes through (non-air blocks), so a wrong "visible" is easy to spot. */
    static String lineBlocks(Minecraft mc, long key) {
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        float[] wt = occ.witness(key);
        if (wt == null || wt[3] != 0 || mc.world == null) {
            return null;
        }
        double ax = occ.camX(), ay = occ.camY(), az = occ.camZ(), dx = wt[0] - ax, dy = wt[1] - ay, dz = wt[2] - az;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        java.util.LinkedHashMap<String, Integer> seen = new java.util.LinkedHashMap<>();
        long last = Long.MIN_VALUE;
        for (double t = 0; t <= len; t += 0.1) {
            int x = (int) Math.floor(ax + dx * t / len), y = (int) Math.floor(ay + dy * t / len), z = (int) Math.floor(az + dz * t / len);
            long id = ((long) x << 40) ^ ((long) y << 20) ^ z;
            if (id == last) {
                continue;
            }
            last = id;
            IBlockState s = mc.world.getBlockState(new BlockPos(x, y, z));
            if (s.getMaterial() == net.minecraft.block.material.Material.AIR) {
                continue;
            }
            String n = String.valueOf(s.getBlock().getRegistryName());
            if (n.startsWith("minecraft:")) {
                n = n.substring(10);
            }
            seen.merge(n, 1, Integer::sum);
        }
        if (seen.isEmpty()) {
            return String.format("line of sight (%.0f blocks) passes only through air", len);
        }
        StringBuilder b = new StringBuilder(String.format("line of sight (%.0f blocks) passes through:", len));
        for (java.util.Map.Entry<String, Integer> en : seen.entrySet()) {
            b.append(' ').append(en.getKey()).append(" x").append(en.getValue());
        }
        return b.toString();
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
        long[] keys = viewKeys();
        LongSet skipped = viewSkipped();
        int[] counts = new int[100];
        for (long k : keys) {
            counts[statusOf(k, skipped, null)]++;
        }
        if (!full && !SimplifyConfig.DEBUG.inspectorDetailed) {
            return compactLines(mc, keys, skipped, counts);
        }
        if (frozen()) {
            out.add(String.format("§e§lFROZEN§r§e culling camera (yellow cone): %d sections in its view, %d it can see, %d hidden from it§r",
                    keys.length, keys.length - skipped.size(), skipped.size()));
            out.add("§7colours = from the frozen camera: green = it can see it, pink/purple/blue = hidden from it§r");
        } else {
            out.add(String.format("§6Simplify inspector§r  %d sections in view, %d drawn, %d culled", keys.length,
                    keys.length - skipped.size(), skipped.size()));
        }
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
        if (frozen()) {
            // the frozen camera's own crosshair: where IT looks, from where IT is
            look = new Vec3d(occ.frozenLookX, occ.frozenLookY, occ.frozenLookZ).normalize();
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
                String via = lineBlocks(mc, k);
                if (via != null) {
                    out.add("   §7" + via + "§r");
                }
            }
            shown++;
        }
        return out;
    }

    /** Section under the crosshair (from the frozen camera when frozen), or Long.MIN_VALUE. */
    static long lookedAt(Minecraft mc) {
        if (mc.world == null || mc.getRenderViewEntity() == null) {
            return Long.MIN_VALUE;
        }
        OcclusionCuller occ = OcclusionCuller.INSTANCE;
        Vec3d eye = new Vec3d(occ.camX(), occ.camY(), occ.camZ());
        Vec3d look = mc.getRenderViewEntity().getLook(1f);
        if (mc.gameSettings.thirdPersonView == 2) {
            look = look.scale(-1);
        }
        if (frozen()) {
            look = new Vec3d(occ.frozenLookX, occ.frozenLookY, occ.frozenLookZ).normalize();
        }
        RayTraceResult hit = mc.world.rayTraceBlocks(eye, eye.add(look.scale(256)), false, true, false);
        if (hit == null || hit.getBlockPos() == null) {
            return Long.MIN_VALUE;
        }
        BlockPos p = hit.getBlockPos();
        return TerrainCuller.pack(p.getX() >> 4, p.getY() >> 4, p.getZ() >> 4);
    }

    /** Simple panel: what's drawn, what's hidden, bugs, and one line about the section you're looking at. */
    private static List<String> compactLines(Minecraft mc, long[] keys, LongSet skipped, int[] counts) {
        List<String> out = new ArrayList<>();
        int drawn = keys.length - skipped.size();
        String head = String.format("§aDrawn %d§r  §7·§r  §dHidden %d§r", drawn, skipped.size());
        if (counts[MISSED] > 0) {
            head += String.format("  §7·§r  §b§lBUGS %d§r", counts[MISSED]);
        }
        if (frozen()) {
            head = "§e§lFROZEN§r  " + head;
        }
        out.add(head);
        long k = lookedAt(mc);
        if (k != Long.MIN_VALUE) {
            int st = statusOf(k, skipped, null);
            String what;
            switch (st) {
                case MISSED: what = "§b§ldrawn, but it can't be seen (a bug)"; break;
                case OcclusionCuller.ST_VISIBLE: what = "§adrawn: can be seen"; break;
                case OcclusionCuller.ST_STALE: case OcclusionCuller.ST_UNTESTED: case OcclusionCuller.ST_HIDDEN_DRIFTED:
                    what = "§edrawn: being re-checked"; break;
                case OcclusionCuller.ST_RAYS: case OcclusionCuller.ST_MAP: what = "§dhidden: behind something"; break;
                case OcclusionCuller.ST_FLOOD: what = "§dhidden: sealed off"; break;
                case OcclusionCuller.ST_VIEW: what = "§dhidden: only visible from off screen"; break;
                case OcclusionCuller.ST_FOG: what = "§dhidden: in the fog"; break;
                default: what = "§7" + label(st); break;
            }
            out.add("§fLooking at§r (white box): " + what + "§r");
            String via = lineBlocks(mc, k);
            if (via != null) {
                out.add("§7  " + via + "§r");
            }
        }
        if (OcclusionCuller.INSTANCE.cameraInSolid()) {
            out.add("§ccamera is inside a block: culling sees through it§r");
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
                long[] keys = viewKeys();
                LongSet skipped = viewSkipped();
                for (long k : keys) {
                    StringBuilder why = new StringBuilder();
                    int st = statusOf(k, skipped, why);
                    String via = OcclusionCuller.isCulledStatus(st) ? null : lineBlocks(mc, k);
                    pw.println(label(st) + " :: " + why + (via != null ? " | " + via : ""));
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
