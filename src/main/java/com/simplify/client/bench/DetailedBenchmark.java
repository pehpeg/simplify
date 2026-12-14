package com.simplify.client.bench;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import com.simplify.client.cull.TerrainCuller;
import net.minecraft.client.Minecraft;
import net.minecraft.util.text.TextComponentString;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * "/simplify bench detailed": measures FPS with everything on, everything off, and with one feature group off at a
 * time, to find which feature costs or saves frame time on this machine. ~90 s, stand still.
 */
public final class DetailedBenchmark {
    private static final long SETTLE_NS = 2_000_000_000L, MEASURE_NS = 4_000_000_000L;

    private static final class Variant {
        final String label;
        final Runnable apply;
        final boolean remesh; // rebuild every chunk mesh first (and wait), so leaf variants compare like with like

        Variant(String label, Runnable apply) {
            this(label, apply, false);
        }

        Variant(String label, Runnable apply, boolean remesh) {
            this.label = label;
            this.apply = apply;
            this.remesh = remesh;
        }
    }

    // every setting a variant touches, saved at start and restored before each variant and at the end
    private static boolean sEnabled, sLod, sDensLod, sCullEnt, sCullTile, sCullTerrain, sCullPart, sEntDist, sGen, sThrottle, sSpread;
    private static SimplifyConfig.LeafMode sLeaves;

    private static void save() {
        sEnabled = SimplifyConfig.enabled;
        sLod = SimplifyConfig.ENTITIES.lodEnabled;
        sDensLod = SimplifyConfig.ENTITIES.densityLodEnabled;
        sCullEnt = SimplifyConfig.OCCLUSION.cullEntities;
        sCullTile = SimplifyConfig.OCCLUSION.cullTileEntities;
        sCullTerrain = SimplifyConfig.OCCLUSION.cullTerrain;
        sCullPart = SimplifyConfig.OCCLUSION.cullParticles;
        sEntDist = SimplifyConfig.ENTITIES.distanceCulling;
        sGen = SimplifyConfig.SERVER.adaptiveGeneration;
        sThrottle = SimplifyConfig.SERVER.throttleDistantMobs;
        sSpread = SimplifyConfig.SERVER.spreadAutosave;
        sLeaves = SimplifyConfig.LEAVES.mode;
    }

    private static void restore() {
        SimplifyConfig.enabled = sEnabled;
        SimplifyConfig.ENTITIES.lodEnabled = sLod;
        SimplifyConfig.ENTITIES.densityLodEnabled = sDensLod;
        SimplifyConfig.OCCLUSION.cullEntities = sCullEnt;
        SimplifyConfig.OCCLUSION.cullTileEntities = sCullTile;
        SimplifyConfig.OCCLUSION.cullTerrain = sCullTerrain;
        SimplifyConfig.OCCLUSION.cullParticles = sCullPart;
        SimplifyConfig.ENTITIES.distanceCulling = sEntDist;
        SimplifyConfig.SERVER.adaptiveGeneration = sGen;
        SimplifyConfig.SERVER.throttleDistantMobs = sThrottle;
        SimplifyConfig.SERVER.spreadAutosave = sSpread;
        SimplifyConfig.LEAVES.mode = sLeaves;
    }

    private static final Runnable ALL_ON = () -> SimplifyConfig.enabled = true;
    // every variant sits between two "all on" rounds and is compared only with those neighbours
    private static final Variant[] VARIANTS = {
            new Variant("all on", ALL_ON),
            new Variant("all off", () -> SimplifyConfig.enabled = false),
            new Variant("all on", ALL_ON),
            new Variant("no entity LOD", () -> {
                SimplifyConfig.ENTITIES.lodEnabled = false;
                SimplifyConfig.ENTITIES.densityLodEnabled = false;
            }),
            new Variant("all on", ALL_ON),
            new Variant("no entity culling", () -> {
                SimplifyConfig.OCCLUSION.cullEntities = false;
                SimplifyConfig.OCCLUSION.cullTileEntities = false;
                SimplifyConfig.ENTITIES.distanceCulling = false;
            }),
            new Variant("all on", ALL_ON),
            new Variant("no cave culling", () -> SimplifyConfig.OCCLUSION.cullTerrain = false),
            new Variant("all on", ALL_ON),
            new Variant("no particle culling", () -> SimplifyConfig.OCCLUSION.cullParticles = false),
            new Variant("all on", ALL_ON),
            new Variant("no server tweaks", () -> {
                SimplifyConfig.SERVER.adaptiveGeneration = false;
                SimplifyConfig.SERVER.throttleDistantMobs = false;
                SimplifyConfig.SERVER.spreadAutosave = false;
            }),
            new Variant("all on (re-meshed)", ALL_ON, true),
            new Variant("leaves vanilla", () -> SimplifyConfig.LEAVES.mode = SimplifyConfig.LeafMode.OFF, true),
            new Variant("all on (re-meshed)", ALL_ON, true),
            new Variant("leaves interior", () -> SimplifyConfig.LEAVES.mode = SimplifyConfig.LeafMode.INTERIOR, true),
            new Variant("all on (re-meshed)", ALL_ON, true),
            new Variant("leaves hollow", () -> SimplifyConfig.LEAVES.mode = SimplifyConfig.LeafMode.HOLLOW, true),
            new Variant("all on (re-meshed)", ALL_ON, true),
            new Variant("all off", () -> SimplifyConfig.enabled = false),
            new Variant("all on", ALL_ON),
    };

    private static boolean running;
    private static int phase;
    private static long phaseStart, lastFrame;
    private static float[] cur = new float[4096];
    private static int curN;
    private static final double[][] result = new double[VARIANTS.length][];
    private static double startX, startY, startZ;
    public static volatile List<String> lastResult;

    public static boolean isRunning() {
        return running;
    }

    public static void start() {
        Minecraft mc = Minecraft.getMinecraft();
        if (running || Benchmark.isRunning() || mc.player == null) {
            return;
        }
        save();
        running = true;
        phase = 0;
        meshedLeaves = SimplifyConfig.enabled ? SimplifyConfig.LEAVES.mode : SimplifyConfig.LeafMode.OFF;
        begin(System.nanoTime());
        startX = mc.player.posX;
        startY = mc.player.posY;
        startZ = mc.player.posZ;
        say(mc, "§6[Simplify]§r Detailed benchmark started: stand still and don't open menus (~"
                + Math.round(VARIANTS.length * (SETTLE_NS + MEASURE_NS) / 1e9) + " s).");
    }

    private static SimplifyConfig.LeafMode meshedLeaves;
    private static long settleNs = SETTLE_NS;

    private static void begin(long now) {
        restore();
        if (VARIANTS[phase].label.startsWith("all")) {
            VARIANTS[phase].apply.run();
        } else {
            SimplifyConfig.enabled = true;
            VARIANTS[phase].apply.run();
        }
        TerrainCuller.requestRebuild();
        // leaf culling only shows after chunks are re-meshed: do that, and give it time
        // Leaves are only re-meshed in the leaf rounds (and their two 'all on' neighbours, re-meshed too, so all three
        // get the same time to finish). Everywhere else the leaf meshes stay as they are: leaves have their own test.
        settleNs = SETTLE_NS;
        if (VARIANTS[phase].remesh) {
            SimplifyConfig.LeafMode leaves = SimplifyConfig.enabled ? SimplifyConfig.LEAVES.mode : SimplifyConfig.LeafMode.OFF;
            com.simplify.client.SimplifyClient.meshedLeaves = leaves;
            meshedLeaves = leaves;
            Minecraft.getMinecraft().renderGlobal.loadRenderers();
            settleNs = 20_000_000_000L;
        }
        phaseStart = now;
        curN = 0;
        lastFrame = 0;
    }

    public static void onFrame() {
        if (!running) {
            return;
        }
        long now = System.nanoTime();
        if (lastFrame != 0 && now - phaseStart >= settleNs) {
            if (curN == cur.length) {
                cur = Arrays.copyOf(cur, cur.length * 2);
            }
            cur[curN++] = (now - lastFrame) / 1e6f;
        }
        lastFrame = now;
    }

    public static void onClientTick() {
        if (!running) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player == null) {
            stop(mc, "world closed");
            return;
        }
        double dx = mc.player.posX - startX, dy = mc.player.posY - startY, dz = mc.player.posZ - startZ;
        if (dx * dx + dy * dy + dz * dz > 4 || mc.currentScreen != null) {
            stop(mc, "you moved or opened a menu");
            return;
        }
        long now = System.nanoTime();
        if (now - phaseStart < settleNs + MEASURE_NS) {
            return;
        }
        result[phase] = stats(Arrays.copyOf(cur, curN));
        phase++;
        if (phase >= VARIANTS.length) {
            report(mc);
            stop(mc, null);
            return;
        }
        begin(now);
    }

    private static double[] stats(float[] f) {
        if (f.length == 0) {
            return new double[]{0, 0};
        }
        double ms = 0;
        for (float x : f) {
            ms += x;
        }
        float[] s = f.clone();
        Arrays.sort(s);
        int worst = Math.max(1, s.length / 100);
        double w = 0;
        for (int i = s.length - worst; i < s.length; i++) {
            w += s[i];
        }
        return new double[]{1000.0 * f.length / ms, 1000.0 * worst / w};
    }

    private static void report(Minecraft mc) {
        List<String> lines = new ArrayList<>();
        lines.add("§6[Simplify]§r Detailed benchmark: each change vs the 'all on' rounds right before and after it");
        lines.add("  (negative = that feature was helping; positive = it was costing FPS)");
        for (int i = 1; i < VARIANTS.length; i += 2) {
            double onAvg = (result[i - 1][0] + result[i + 1][0]) / 2, onLow = (result[i - 1][1] + result[i + 1][1]) / 2;
            lines.add(String.format("  %-20s avg %5.1f vs %5.1f (%+4.0f%%) | 1%% low %5.1f vs %5.1f (%+4.0f%%)", VARIANTS[i].label,
                    result[i][0], onAvg, onAvg > 0 ? 100 * (result[i][0] - onAvg) / onAvg : 0,
                    result[i][1], onLow, onLow > 0 ? 100 * (result[i][1] - onLow) / onLow : 0));
        }
        lastResult = lines;
        for (String l : lines) {
            say(mc, l);
            Simplify.LOG.info(l.replaceAll("§.", ""));
        }
    }

    private static void stop(Minecraft mc, String cancelled) {
        running = false;
        restore();
        TerrainCuller.requestRebuild();
        SimplifyConfig.LeafMode leaves = SimplifyConfig.enabled ? SimplifyConfig.LEAVES.mode : SimplifyConfig.LeafMode.OFF;
        if (leaves != meshedLeaves) {
            com.simplify.client.SimplifyClient.meshedLeaves = leaves;
            Minecraft.getMinecraft().renderGlobal.loadRenderers();
        }
        if (cancelled != null) {
            say(mc, "§6[Simplify]§r Detailed benchmark cancelled: " + cancelled + ".");
        }
    }

    private static void say(Minecraft mc, String s) {
        if (mc.player != null) {
            mc.player.sendMessage(new TextComponentString(s));
        }
    }

    private DetailedBenchmark() {
    }
}
