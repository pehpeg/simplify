package com.simplify.client.bench;

/**
 * Main-thread time spent in Simplify's own code, measured only while a benchmark runs (zero cost otherwise).
 * Usage: {@code long t = SelfTime.start(); try { ... } finally { SelfTime.stop(t); }}
 */
public final class SelfTime {
    public static volatile boolean on;
    private static long nanos;
    private static int depth;

    public static long start() {
        if (!on) {
            return 0L;
        }
        depth++;
        return System.nanoTime();
    }

    public static void stop(long t) {
        if (t == 0L) {
            return;
        }
        // nested calls (a hook inside a hook) count once
        if (--depth == 0) {
            nanos += System.nanoTime() - t;
        }
    }

    /** Returns the time accumulated since the last call and resets it (main thread). */
    public static long take() {
        long n = nanos;
        nanos = 0;
        return n;
    }

    public static void reset() {
        nanos = 0;
        depth = 0;
    }

    private SelfTime() {
    }
}
