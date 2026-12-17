package com.simplify.client.bench;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import com.simplify.client.cull.TerrainCuller;
import net.minecraft.client.Minecraft;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.text.TextComponentString;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * In-game benchmark: alternates Simplify on/off (2 rounds each, so slow drifts cancel out), measures frame times
 * and the built-in server's tick time in each, and Simplify's own main-thread time while on. Results go to chat
 * and the log. The player should stand still.
 */
public final class Benchmark {
    private static final long SETTLE_NS = 1_500_000_000L, MEASURE_NS = 4_000_000_000L, WARMUP_NS = 2_000_000_000L;
    // on, off, off, on, on, off, off, on: a steady drift (world still loading) cancels out
    private static final boolean[] PHASES = {true, false, false, true, true, false, false, true};

    private static boolean running;
    /** Lines of the last finished benchmark (for the automated test). */
    public static volatile List<String> lastResult;
    private static boolean originalEnabled;
    private static int phase = -1; // -1 = warm-up
    private static long phaseStart, lastFrame;
    private static double startX, startY, startZ;
    private static final List<float[]> frames = new ArrayList<>(); // per phase
    private static float[] cur = new float[4096];
    private static int curN;
    private static long selfNanos;
    private static final long[] parts = new long[SelfTime.NAMES.length];
    private static long partFrames;
    private static int blankFrames;
    private static long selfFrames;
    private static final double[] serverMs = new double[PHASES.length];
    private static final double[] bgCpuPerSec = new double[PHASES.length];
    private static long bgCpuStart;

    /** CPU time used so far by Simplify's own background threads (culling), in ns. */
    private static long backgroundCpuNs() {
        try {
            java.lang.management.ThreadMXBean mx = java.lang.management.ManagementFactory.getThreadMXBean();
            if (!mx.isThreadCpuTimeSupported()) {
                return 0;
            }
            long sum = 0;
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (t.getName().startsWith("Simplify")) {
                    long c = mx.getThreadCpuTime(t.getId());
                    if (c > 0) {
                        sum += c;
                    }
                }
            }
            return sum;
        } catch (Throwable t) {
            return 0;
        }
    }
    private static final long[] selfPerPhase = new long[PHASES.length];
    private static final int[] framesPerPhase = new int[PHASES.length];

    /** F3 was open when the benchmark started (restored at the end). */
    private static boolean hadDebugScreen;

    public static boolean isRunning() {
        return running;
    }

    public static void start() {
        Minecraft mc = Minecraft.getMinecraft();
        if (running || mc.player == null || mc.world == null) {
            return;
        }
        running = true;
        // F3 draws its text one character at a time, and with Simplify on it has Simplify's extra lines: measured
        // at +8% of the frame. Measure the game, not the debug screen.
        hadDebugScreen = mc.gameSettings.showDebugInfo;
        mc.gameSettings.showDebugInfo = false;
        originalEnabled = SimplifyConfig.enabled;
        SimplifyConfig.enabled = true;
        TerrainCuller.requestRebuild();
        phase = -1;
        phaseStart = System.nanoTime();
        lastFrame = 0;
        frames.clear();
        curN = 0;
        java.util.Arrays.fill(parts, 0);
        partFrames = 0;
        blankFrames = 0;
        startX = mc.player.posX;
        startY = mc.player.posY;
        startZ = mc.player.posZ;
        SelfTime.reset();
        SelfTime.on = true;
        say(mc, "§6[Simplify]§r Benchmark started: stand still and don't open menus (~"
                + Math.round((WARMUP_NS + PHASES.length * (SETTLE_NS + MEASURE_NS)) / 1e9) + " s).");
    }

    /** Render tick START/END (main thread). */
    public static void onFrame(boolean frameStart) {
        if (!running || !frameStart) {
            return;
        }
        long now = System.nanoTime();
        Minecraft.getMinecraft().gameSettings.showDebugInfo = false; // something may have reopened it
        if (phase >= 0 && TerrainCuller.isActive() && TerrainCuller.listsSinceActive > 0 && TerrainCuller.sectionsConsidered == 0) {
            blankFrames++; // nothing in Relictium's list: the world is reloading (shouldn't happen during a benchmark)
        }
        if (lastFrame != 0 && phase >= 0 && now - phaseStart >= SETTLE_NS) {
            if (curN == cur.length) {
                cur = Arrays.copyOf(cur, cur.length * 2);
            }
            cur[curN++] = (now - lastFrame) / 1e6f;
            selfNanos += SelfTime.takeInto(PHASES[phase] ? parts : null);
            selfFrames++;
            if (PHASES[phase]) {
                partFrames++;
            }
        } else {
            SelfTime.takeInto(null); // discard settle time
        }
        lastFrame = now;
    }

    /** Client tick (main thread): phase changes, cancel checks. */
    public static void onClientTick() {
        if (!running) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player == null || mc.world == null) {
            finish(mc, "world closed");
            return;
        }
        double dx = mc.player.posX - startX, dy = mc.player.posY - startY, dz = mc.player.posZ - startZ;
        if (dx * dx + dy * dy + dz * dz > 4) {
            finish(mc, "you moved");
            return;
        }
        if (mc.currentScreen != null) {
            finish(mc, "a menu was opened");
            return;
        }
        long now = System.nanoTime();
        long len = phase < 0 ? WARMUP_NS : SETTLE_NS + MEASURE_NS;
        if (now - phaseStart < len) {
            return;
        }
        if (phase >= 0) {
            long cpu = backgroundCpuNs();
            bgCpuPerSec[phase] = (cpu - bgCpuStart) / ((now - phaseStart) / 1e9);
            frames.add(Arrays.copyOf(cur, curN));
            serverMs[phase] = serverTickMs(mc);
            selfPerPhase[phase] = selfFrames > 0 ? selfNanos / selfFrames : 0;
            framesPerPhase[phase] = curN;
        }
        curN = 0;
        selfNanos = 0;
        selfFrames = 0;
        phase++;
        if (phase >= PHASES.length) {
            report(mc);
            finish(mc, null);
            return;
        }
        SimplifyConfig.enabled = PHASES[phase];
        TerrainCuller.requestRebuild();
        phaseStart = now;
        bgCpuStart = backgroundCpuNs();
    }

    private static double serverTickMs(Minecraft mc) {
        IntegratedServer s = mc.getIntegratedServer();
        if (s == null) {
            return -1;
        }
        long sum = 0;
        for (long t : s.tickTimeArray) {
            sum += t;
        }
        return sum / (double) s.tickTimeArray.length / 1e6;
    }

    private static void report(Minecraft mc) {
        double[] onStats = combine(true), offStats = combine(false);
        double srvOn = avgServer(true), srvOff = avgServer(false);
        double selfMs = 0;
        int n = 0;
        for (int i = 0; i < PHASES.length; i++) {
            if (PHASES[i]) {
                selfMs += selfPerPhase[i] / 1e6;
                n++;
            }
        }
        selfMs /= Math.max(1, n);
        double frameMsOn = onStats[0] > 0 ? 1000.0 / onStats[0] : 0;
        List<String> lines = new ArrayList<>();
        lines.add("§6[Simplify]§r Benchmark results (4 x 4 s each, alternating, same spot):");
        lines.add(String.format("  §aON §r: %.0f fps avg, %.0f fps 1%% low%s", onStats[0], onStats[1],
                srvOn >= 0 ? String.format(", server %.1f ms/tick", srvOn) : ""));
        lines.add(String.format("  §cOFF§r: %.0f fps avg, %.0f fps 1%% low%s", offStats[0], offStats[1],
                srvOff >= 0 ? String.format(", server %.1f ms/tick", srvOff) : ""));
        lines.add(String.format("  Simplify's own main-thread time: %.2f ms per frame (%.1f%% of a frame)", selfMs,
                frameMsOn > 0 ? 100 * selfMs / frameMsOn : 0));
        double bg = 0;
        int nb = 0;
        for (int i = 0; i < PHASES.length; i++) {
            if (PHASES[i]) {
                bg += bgCpuPerSec[i];
                nb++;
            }
        }
        bg /= Math.max(1, nb);
        lines.add(String.format("  Simplify's background threads: %.0f%% of one CPU core%s", bg / 1e7,
                blankFrames > 6 ? String.format(" | WARNING: %d frames without terrain (the world reloaded during the benchmark)", blankFrames) : ""));
        // where Simplify's own time goes (only worth showing when it's noticeable)
        if (selfMs >= 0.3 && partFrames > 0) {
            Integer[] idx = new Integer[parts.length];
            for (int i = 0; i < idx.length; i++) {
                idx[i] = i;
            }
            java.util.Arrays.sort(idx, (a, b) -> Long.compare(parts[b], parts[a]));
            StringBuilder sb = new StringBuilder("  Biggest parts: ");
            for (int i = 0; i < 3; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(String.format("%s %.2f ms", SelfTime.NAMES[idx[i]], parts[idx[i]] / 1e6 / partFrames));
            }
            lines.add(sb.toString());
        }
        double[] ratios = new double[PHASES.length / 2];
        for (int r = 0; r < ratios.length; r++) {
            int a = 2 * r, b = 2 * r + 1;
            double fa = fps(frames.get(a)), fb = fps(frames.get(b));
            double on = PHASES[a] ? fa : fb, off = PHASES[a] ? fb : fa;
            ratios[r] = off > 0 ? 100 * (on - off) / off : 0;
        }
        double[] sorted = ratios.clone();
        Arrays.sort(sorted);
        double median = (sorted[sorted.length / 2 - 1] + sorted[sorted.length / 2]) / 2;
        lines.add(String.format("  Round by round: %s (median %+.0f%%; if these disagree a lot, the world was still busy - run it again)",
                fmtRounds(ratios), median));
        lines.add(String.format("  => %s%.0f%% average FPS, %s%.0f%% 1%% lows", onStats[0] >= offStats[0] ? "+" : "",
                pct(onStats[0], offStats[0]), onStats[1] >= offStats[1] ? "+" : "", pct(onStats[1], offStats[1])));
        lastResult = lines;
        for (String l : lines) {
            say(mc, l);
            Simplify.LOG.info(l.replaceAll("§.", ""));
        }
    }

    private static double fps(float[] f) {
        double ms = 0;
        for (float x : f) {
            ms += x;
        }
        return ms > 0 ? 1000.0 * f.length / ms : 0;
    }

    private static String fmtRounds(double[] r) {
        StringBuilder sb = new StringBuilder();
        for (double v : r) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(String.format("%+.0f%%", v));
        }
        return sb.toString();
    }

    private static double pct(double a, double b) {
        return b > 0 ? 100 * (a - b) / b : 0;
    }

    private static double avgServer(boolean on) {
        double s = 0;
        int n = 0;
        for (int i = 0; i < PHASES.length; i++) {
            if (PHASES[i] == on && serverMs[i] >= 0) {
                s += serverMs[i];
                n++;
            }
        }
        return n == 0 ? -1 : s / n;
    }

    /** {average fps, 1% low fps (average of the slowest 1% of frames)} over all phases with that setting. */
    private static double[] combine(boolean on) {
        int total = 0;
        double ms = 0;
        for (int i = 0; i < frames.size(); i++) {
            if (PHASES[i] == on) {
                for (float f : frames.get(i)) {
                    ms += f;
                }
                total += frames.get(i).length;
            }
        }
        if (total == 0) {
            return new double[]{0, 0};
        }
        float[] all = new float[total];
        int k = 0;
        for (int i = 0; i < frames.size(); i++) {
            if (PHASES[i] == on) {
                float[] f = frames.get(i);
                System.arraycopy(f, 0, all, k, f.length);
                k += f.length;
            }
        }
        Arrays.sort(all);
        int worst = Math.max(1, total / 100);
        double w = 0;
        for (int i = total - worst; i < total; i++) {
            w += all[i];
        }
        return new double[]{1000.0 * total / ms, 1000.0 * worst / w};
    }

    private static void finish(Minecraft mc, String cancelledBecause) {
        running = false;
        mc.gameSettings.showDebugInfo = hadDebugScreen;
        SelfTime.on = false;
        SelfTime.reset();
        SimplifyConfig.enabled = originalEnabled;
        TerrainCuller.requestRebuild();
        if (cancelledBecause != null) {
            say(mc, "§6[Simplify]§r Benchmark cancelled: " + cancelledBecause + ".");
        }
    }

    private static void say(Minecraft mc, String s) {
        if (mc.player != null) {
            mc.player.sendMessage(new TextComponentString(s));
        }
    }

    private Benchmark() {
    }
}
