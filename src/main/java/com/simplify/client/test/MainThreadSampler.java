package com.simplify.client.test;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import net.minecraft.client.Minecraft;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/**
 * Test-only sampling profiler for the game's main thread. While the built-in benchmark runs it takes a stack sample
 * about every millisecond and files it under "Simplify on" or "Simplify off" (whichever the benchmark has switched
 * to). Writes simplify-profile.txt: which methods and which mods take more of the frame with Simplify on than off.
 */
final class MainThreadSampler implements Runnable {

    private final Thread target;
    private final Map<String, int[]> inclusive = new HashMap<>(); // key -> {on, off}
    private final Map<String, int[]> self = new HashMap<>();
    private final Map<String, int[]> mods = new HashMap<>();
    private final int[] total = new int[2];
    /** For the hottest self methods: who called them (first frame outside GL/LWJGL/JNI and outside vanilla state helpers). */
    private final Map<String, Map<String, int[]>> callers = new HashMap<>();
    private final Map<String, int[]> chains = new HashMap<>();
    // focus method -> (direct callee + where the time ends up) -> {on, off}
    private final Map<String, Map<String, int[]>> inside = new HashMap<>();
    private static final List<String> FOCUS = java.util.Arrays.asList(System.getProperty("simplify.profile.focus",
            "TerrainHooks.renderChunkLayerInner,VkTerrainRenderer.renderLayer,VkTerrainRenderer.compositeInner,"
                    + "VkTerrainRenderer.submitFrame,VkTerrainRenderer.beginFrame,RenderGlobal.func_174982_a,GlGuard.hud").split(","));
    private boolean wrote;

    MainThreadSampler(Thread target) {
        this.target = target;
    }

    static void startFor(Thread clientThread) {
        Thread t = new Thread(new MainThreadSampler(clientThread), "Simplify Test Sampler");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void run() {
        try {
            boolean seen = false;
            while (true) {
                boolean running = com.simplify.client.bench.Benchmark.isRunning();
                if (running) {
                    seen = true;
                    sample();
                    Thread.sleep(1);
                } else {
                    if (seen && !wrote) {
                        write();
                        wrote = true;
                        return;
                    }
                    Thread.sleep(20);
                }
            }
        } catch (Throwable t) {
            Simplify.LOG.warn("[Sampler] stopped", t);
        }
    }

    private void sample() {
        StackTraceElement[] st = target.getStackTrace();
        if (st.length == 0) {
            return;
        }
        int b = SimplifyConfig.enabled ? 0 : 1;
        total[b]++;
        Set<String> seenM = new HashSet<>(), seenMod = new HashSet<>();
        for (StackTraceElement e : st) {
            String key = shortName(e);
            if (seenM.add(key)) {
                inclusive.computeIfAbsent(key, k -> new int[2])[b]++;
            }
            String mod = modOf(e);
            if (mod != null && seenMod.add(mod)) {
                mods.computeIfAbsent(mod, k -> new int[2])[b]++;
            }
        }
        String top = shortName(st[0]);
        self.computeIfAbsent(top, k -> new int[2])[b]++;
        Set<String> seenF = new HashSet<>();
        for (int f = st.length - 1; f >= 1; f--) {
            String fk = shortName(st[f]);
            if (FOCUS.contains(fk) && seenF.add(fk)) {
                String child = shortName(st[f - 1]);
                String key = f - 1 == 0 ? child + "  (itself)" : child + "  ... " + top;
                inside.computeIfAbsent(fk, k -> new HashMap<>()).computeIfAbsent(key, k -> new int[2])[b]++;
            }
        }
        // caller: the first frame that is not LWJGL/JNI/GlStateManager-style plumbing, plus a short chain above it
        int i = 1;
        while (i < st.length && isPlumbing(st[i])) {
            i++;
        }
        if (i < st.length) {
            StringBuilder chain = new StringBuilder(shortName(st[i]));
            for (int j = i + 1, n = 0; j < st.length && n < 3; j++) {
                if (!isPlumbing(st[j])) {
                    chain.append(" <- ").append(shortName(st[j]));
                    n++;
                }
            }
            callers.computeIfAbsent(top, k -> new HashMap<>()).computeIfAbsent(chain.toString(), k -> new int[2])[b]++;
        }
    }

    private static boolean isPlumbing(StackTraceElement e) {
        String c = e.getClassName();
        return c.startsWith("org.lwjgl") || c.startsWith("sun.") || c.startsWith("java.")
                || c.endsWith("GlStateManager") || c.endsWith("OpenGlHelper") || c.endsWith(".JNI")
                || e.getMethodName().startsWith("mixinextras$bridge") || c.contains("$$Lambda");
    }

    private static String shortName(StackTraceElement e) {
        String c = e.getClassName();
        int dot = c.lastIndexOf('.');
        return (dot >= 0 ? c.substring(dot + 1) : c) + "." + e.getMethodName();
    }

    private static String modOf(StackTraceElement e) {
        String c = e.getClassName(), m = e.getMethodName();
        if (c.startsWith("com.simplify") || m.contains("$simplify$")) {
            return "Simplify";
        }
        if (c.startsWith("net.vulkanmodnext") || m.contains("vulkanmodnex")) {
            return "VulkanMod-Next";
        }
        if (c.startsWith("org.lwjgl")) {
            return "LWJGL (driver calls)";
        }
        if (c.startsWith("net.minecraft") || c.startsWith("net.minecraftforge") || c.startsWith("java.") || c.startsWith("sun.")) {
            return null;
        }
        String[] p = c.split("\\.");
        return p.length >= 2 ? p[0] + "." + p[1] : c;
    }

    private void write() throws Exception {
        List<String> out = new ArrayList<>();
        out.add(String.format("Main-thread samples during the benchmark: Simplify ON %d, OFF %d (about 1 per ms)", total[0], total[1]));
        out.add("Percent = share of samples where the method/mod was anywhere on the stack (inclusive), or on top (self).");
        out.add("");
        out.add("== Mods (inclusive), ON vs OFF ==");
        table(out, mods, 30);
        out.add("");
        out.add("== Methods (inclusive) with the biggest ON-minus-OFF difference ==");
        table(out, inclusive, 45);
        out.add("");
        out.add("== Methods (self, i.e. where the time is actually spent) with the biggest ON-minus-OFF difference ==");
        table(out, self, 30);
        out.add("");
        out.add("== Top methods (self) with Simplify ON ==");
        List<Map.Entry<String, int[]>> top = new ArrayList<>(self.entrySet());
        top.sort((a, b2) -> Integer.compare(b2.getValue()[0], a.getValue()[0]));
        for (int i = 0; i < Math.min(30, top.size()); i++) {
            Map.Entry<String, int[]> en = top.get(i);
            out.add(String.format("  %6.2f%%  %s", pct(en.getValue()[0], 0), en.getKey()));
        }
        out.add("");
        out.add("== Who calls the hottest methods (Simplify ON | OFF, % of all samples) ==");
        for (int i = 0; i < Math.min(12, top.size()); i++) {
            String m = top.get(i).getKey();
            out.add(String.format("  %s  (%.2f%% | %.2f%%)", m, pct(top.get(i).getValue()[0], 0), pct(top.get(i).getValue()[1], 1)));
            Map<String, int[]> cs = callers.getOrDefault(m, Collections.emptyMap());
            List<Map.Entry<String, int[]>> cl = new ArrayList<>(cs.entrySet());
            cl.sort((a, b2) -> Integer.compare(b2.getValue()[0] + b2.getValue()[1], a.getValue()[0] + a.getValue()[1]));
            for (int j = 0; j < Math.min(6, cl.size()); j++) {
                int[] v = cl.get(j).getValue();
                out.add(String.format("      %5.2f%% | %5.2f%%  %s", pct(v[0], 0), pct(v[1], 1), cl.get(j).getKey()));
            }
        }
        out.add("");
        out.add("== Inside the focus methods: what they call, and where that time ends up (ON | OFF) ==");
        for (String fm : FOCUS) {
            Map<String, int[]> cs = inside.get(fm);
            if (cs == null) continue;
            int[] tot = inclusive.getOrDefault(fm, new int[2]);
            out.add(String.format("  %s  (%.2f%% | %.2f%%)", fm, pct(tot[0], 0), pct(tot[1], 1)));
            List<Map.Entry<String, int[]>> cl = new ArrayList<>(cs.entrySet());
            cl.sort((a, b2) -> Integer.compare(b2.getValue()[0] + b2.getValue()[1], a.getValue()[0] + a.getValue()[1]));
            for (int j = 0; j < Math.min(14, cl.size()); j++) {
                int[] v = cl.get(j).getValue();
                out.add(String.format("      %5.2f%% | %5.2f%%  %s", pct(v[0], 0), pct(v[1], 1), cl.get(j).getKey()));
            }
        }
        out.add("");
        out.add("== Top methods (inclusive) with Simplify ON ==");
        List<Map.Entry<String, int[]>> inc = new ArrayList<>(inclusive.entrySet());
        inc.sort((a, b2) -> Integer.compare(b2.getValue()[0], a.getValue()[0]));
        for (int i = 0; i < Math.min(60, inc.size()); i++) {
            int[] v = inc.get(i).getValue();
            out.add(String.format("  %6.2f%% | %6.2f%%  %s", pct(v[0], 0), pct(v[1], 1), inc.get(i).getKey()));
        }
        Files.write(new File(Minecraft.getMinecraft().gameDir, "simplify-profile.txt").toPath(), out, StandardCharsets.UTF_8);
        Simplify.LOG.info("[Sampler] wrote simplify-profile.txt ({} + {} samples)", total[0], total[1]);
    }

    private double pct(int n, int b) {
        return total[b] == 0 ? 0 : 100.0 * n / total[b];
    }

    private void table(List<String> out, Map<String, int[]> m, int n) {
        List<Map.Entry<String, int[]>> l = new ArrayList<>(m.entrySet());
        l.sort((a, b) -> Double.compare(Math.abs(pct(b.getValue()[0], 0) - pct(b.getValue()[1], 1)),
                Math.abs(pct(a.getValue()[0], 0) - pct(a.getValue()[1], 1))));
        out.add(String.format("  %7s %7s %7s  %s", "ON", "OFF", "diff", "name"));
        for (int i = 0; i < Math.min(n, l.size()); i++) {
            int[] v = l.get(i).getValue();
            double on = pct(v[0], 0), off = pct(v[1], 1);
            out.add(String.format("  %6.2f%% %6.2f%% %+6.2f  %s", on, off, on - off, l.get(i).getKey()));
        }
    }
}
