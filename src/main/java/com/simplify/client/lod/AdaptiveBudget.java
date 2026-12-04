package com.simplify.client.lod;

/**
 * Turns "how many things were on screen last frame, and how far away" into distance cutoffs, so that only the
 * nearest N get a given level of detail. Uses a distance histogram (0.25-block buckets up to 512 blocks), so it
 * costs O(count) per frame with no sorting. Cutoffs are smoothed: they tighten quickly when a crowd appears and
 * relax slowly when it leaves, which avoids LOD flicker at the boundary.
 */
public final class AdaptiveBudget {
    private static final float BUCKETS_PER_BLOCK = 4f;
    private static final int BUCKETS = 2048;

    private final int[] histogram = new int[BUCKETS];
    private int count;
    private int lastCount;

    /** Record one on-screen object at this squared distance (current frame). */
    public void add(double distSq) {
        int b = (int) (Math.sqrt(distSq) * BUCKETS_PER_BLOCK);
        histogram[b < BUCKETS ? b : BUCKETS - 1]++;
        count++;
    }

    /** Objects recorded in the last finished frame. */
    public int lastCount() {
        return lastCount;
    }

    /**
     * Ends the frame and returns, for each budget, the distance of the budget-th nearest object
     * (Float.POSITIVE_INFINITY if there were fewer objects than the budget).
     */
    public void finishFrame(int[] budgets, float[] out) {
        for (int i = 0; i < budgets.length; i++) {
            out[i] = Float.POSITIVE_INFINITY;
        }
        int seen = 0;
        int next = 0;
        // budgets must be ascending
        for (int b = 0; b < BUCKETS && next < budgets.length; b++) {
            seen += histogram[b];
            while (next < budgets.length && seen > budgets[next]) {
                out[next++] = b / BUCKETS_PER_BLOCK;
            }
        }
        lastCount = count;
        count = 0;
        java.util.Arrays.fill(histogram, 0);
    }

    /** Smooth a cutoff: tighten fast, relax slowly. */
    public static float smooth(float current, float target) {
        if (Float.isInfinite(target)) {
            target = 1024f;
        }
        if (Float.isInfinite(current)) {
            current = 1024f;
        }
        float rate = target < current ? 0.5f : 0.05f;
        return current + (target - current) * rate;
    }

    public static String fmt(float d) {
        return d >= 1000f ? "-" : String.format("%.1f", d);
    }
}
