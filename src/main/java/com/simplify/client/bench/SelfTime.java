package com.simplify.client.bench;

/**
 * Main-thread time spent in Simplify's own code, by part, measured only while a benchmark runs (zero cost
 * otherwise). Time is exclusive: a part called from inside another part is charged to itself, not twice.
 * Usage: {@code long t = SelfTime.start(SelfTime.ENTITIES); try { ... } finally { SelfTime.stop(t); }}
 */
public final class SelfTime {
    public static final int ENTITIES = 0, BLOCK_ENTITIES = 1, PARTICLES = 2, TERRAIN_LISTS = 3, TERRAIN_FRAME = 4,
            SECTION_SCAN = 5, OTHER = 6;
    public static final String[] NAMES = {"entity checks", "block entity checks", "particle checks",
            "terrain skip checks (per chunk list rebuild)", "terrain per-frame update", "section list scan", "other"};

    public static volatile boolean on;
    private static final long[] cat = new long[NAMES.length];
    private static final long[] start = new long[32], child = new long[32];
    private static final int[] which = new int[32];
    private static int depth;

    public static long start(int part) {
        if (!on || depth >= 32) {
            return 0L;
        }
        which[depth] = part;
        child[depth] = 0;
        long t = System.nanoTime();
        start[depth++] = t;
        return 1L;
    }

    public static void stop(long token) {
        if (token == 0L || depth == 0) {
            return;
        }
        long el = System.nanoTime() - start[--depth];
        cat[which[depth]] += el - child[depth];
        if (depth > 0) {
            child[depth - 1] += el;
        }
    }

    /** Adds the time accumulated since the last call to {@code acc} (per part), resets, returns the total. */
    public static long takeInto(long[] acc) {
        long total = 0;
        for (int i = 0; i < cat.length; i++) {
            if (acc != null) {
                acc[i] += cat[i];
            }
            total += cat[i];
            cat[i] = 0;
        }
        return total;
    }

    public static void reset() {
        takeInto(null);
        depth = 0;
    }

    private SelfTime() {
    }
}
