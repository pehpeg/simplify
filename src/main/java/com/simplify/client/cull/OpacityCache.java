package com.simplify.client.cull;

import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Which blocks are opaque, one 4096-bit mask per 16x16x16 section, shared by all culling threads.
 * Built once from the chunk's block storage and kept until a block in it changes (see MixinWorldBlockChanges) or it
 * gets old, instead of looking every block up again on every pass. Ray walks read it directly.
 */
public final class OpacityCache {

    /** One section. {@code bits == null} means nothing opaque in it. */
    static final class Section {
        final long[] bits;
        final long built;
        volatile boolean dirty;

        Section(long[] bits, long built) {
            this.bits = bits;
            this.built = built;
        }

        boolean opaque(int x, int y, int z) {
            if (bits == null) {
                return false;
            }
            int i = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            return (bits[i >>> 6] & (1L << (i & 63))) != 0;
        }
    }

    static final Section EMPTY = new Section(null, Long.MAX_VALUE);

    private static final long MAX_AGE = 5_000_000_000L;
    private static final ConcurrentHashMap<Long, Section> SECTIONS = new ConcurrentHashMap<>();
    private static volatile long now = System.nanoTime();

    static long key(int sx, int sy, int sz) {
        return ((long) (sx & 0x3FFFFF) << 42) | ((long) (sz & 0x3FFFFF) << 20) | (long) (sy & 0xFFFFF);
    }

    /** Called once per culling pass: advances the clock used for ageing and drops old sections. */
    static void tick() {
        long t = System.nanoTime();
        now = t;
        if (SECTIONS.size() > 4096) {
            SECTIONS.values().removeIf(s -> t - s.built > MAX_AGE * 2);
        }
    }

    static Section get(WorldClient w, int sx, int sy, int sz) {
        if (sy < 0 || sy > 15) {
            return EMPTY;
        }
        long k = key(sx, sy, sz);
        Section s = SECTIONS.get(k);
        if (s != null && !s.dirty && now - s.built < MAX_AGE) {
            return s;
        }
        s = build(w, sx, sy, sz);
        if (s == null) {
            return EMPTY; // chunk not loaded: see-through, and not remembered
        }
        SECTIONS.put(k, s);
        return s;
    }

    private static Section build(WorldClient w, int sx, int sy, int sz) {
        try {
            Chunk chunk = w.getChunkProvider().getLoadedChunk(sx, sz);
            if (chunk == null || chunk.isEmpty()) {
                return null;
            }
            ExtendedBlockStorage st = chunk.getBlockStorageArray()[sy];
            long t = System.nanoTime();
            if (st == null || st.isEmpty()) {
                return new Section(null, t);
            }
            long[] bits = new long[64];
            boolean any = false;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        if (st.get(x, y, z).isOpaqueCube()) {
                            int i = (y << 8) | (z << 4) | x;
                            bits[i >>> 6] |= 1L << (i & 63);
                            any = true;
                        }
                    }
                }
            }
            return new Section(any ? bits : null, t);
        } catch (Throwable e) {
            return null; // chunk being unloaded/replaced concurrently
        }
    }

    public static boolean isOpaque(WorldClient w, int x, int y, int z) {
        if (y < 0 || y > 255) {
            return false;
        }
        return get(w, x >> 4, y >> 4, z >> 4).opaque(x, y, z);
    }

    /** A block changed: forget its section (and the neighbour it touches, for blocks on a section edge). */
    public static void invalidateBlock(int x, int y, int z) {
        invalidateRange(x - 1, y - 1, z - 1, x + 1, y + 1, z + 1);
    }

    public static void invalidateRange(int x0, int y0, int z0, int x1, int y1, int z1) {
        int sy0 = Math.max(0, y0 >> 4), sy1 = Math.min(15, y1 >> 4);
        for (int sx = x0 >> 4; sx <= x1 >> 4; sx++) {
            for (int sz = z0 >> 4; sz <= z1 >> 4; sz++) {
                for (int sy = sy0; sy <= sy1; sy++) {
                    Section s = SECTIONS.get(key(sx, sy, sz));
                    if (s != null) {
                        s.dirty = true;
                    }
                }
            }
        }
    }

    public static void clear() {
        SECTIONS.clear();
    }

    private OpacityCache() {
    }
}
