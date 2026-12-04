package com.simplify.client.cull;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

/**
 * Sparse 3D count grid used for high-density LOD (entities and particles).
 * <p>
 * Thinning factors are rounded up to a power of two. Because "hash % 4 == 0" is a subset of
 * "hash % 2 == 0", objects that are visible at a higher factor stay visible when the factor drops,
 * which avoids most of the flicker you get when a crowd grows or shrinks.
 */
public final class DensityGrid {
    private final Long2IntOpenHashMap counts = new Long2IntOpenHashMap();
    private int cellSize = 1;

    public void reset(int cellSize) {
        this.cellSize = Math.max(1, cellSize);
        if (counts.size() > 4096) {
            counts.clear();
            counts.trim(4096);
        } else {
            counts.clear();
        }
    }

    public long key(double x, double y, double z) {
        int cx = (int) Math.floor(x / cellSize);
        int cy = (int) Math.floor(y / cellSize);
        int cz = (int) Math.floor(z / cellSize);
        return pack(cx, cy, cz);
    }

    /** @return the count before adding. */
    public int add(long key) {
        return counts.addTo(key, 1);
    }

    public int cellSize() {
        return cellSize;
    }

    /** Lower corner (in blocks) of the cell containing v. */
    public double cellMin(double v) {
        return Math.floor(v / cellSize) * cellSize;
    }

    public int count(long key) {
        return counts.get(key);
    }

    /** 1 = no thinning; otherwise a power of two such that roughly {@code budget} objects remain. */
    public int thinningFactor(long key, int budget) {
        int c = counts.get(key);
        if (c <= budget) {
            return 1;
        }
        int ratio = (c + budget - 1) / budget;
        return Integer.highestOneBit(ratio - 1) << 1;
    }

    /** Stable pseudo-random selector; keeps objects whose mixed hash is divisible by {@code factor}. */
    public static boolean keep(int stableId, int factor) {
        if (factor <= 1) {
            return true;
        }
        int h = stableId * 0x9E3779B9;
        h ^= h >>> 15;
        return (h & (factor - 1)) == 0;
    }

    private static long pack(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (long) (y & 0xFFF);
    }
}
