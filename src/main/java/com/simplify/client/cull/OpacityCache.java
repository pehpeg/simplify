package com.simplify.client.cull;

import com.simplify.SimplifyConfig;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumBlockRenderType;
import net.minecraft.util.EnumFacing;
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
        /** Air blocks (nothing to draw there); null = no air at all. Only used by the occluder map. */
        long[] air;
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

    static final long[] ALL_AIR = new long[64];
    static {
        java.util.Arrays.fill(ALL_AIR, -1L);
    }
    static final Section EMPTY = new Section(null, Long.MAX_VALUE);
    static {
        EMPTY.air = ALL_AIR;
    }

    private static final long MAX_AGE = 60_000_000_000L; // changes are reported by MixinWorldBlockChanges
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
                Section e = new Section(null, t);
                e.air = ALL_AIR;
                return e;
            }
            long[] bits = new long[64];
            long[] air = new long[64];
            boolean any = false, anyAir = false;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        IBlockState bs = st.get(x, y, z);
                        int i = (y << 8) | (z << 4) | x;
                        if (occludes(bs)) {
                            bits[i >>> 6] |= 1L << (i & 63);
                            any = true;
                        } else if (bs.getMaterial() == Material.AIR) {
                            air[i >>> 6] |= 1L << (i & 63);
                            anyAir = true;
                        }
                    }
                }
            }
            Section s = new Section(any ? bits : null, t);
            s.air = anyAir ? air : null;
            return s;
        } catch (Throwable e) {
            return null; // chunk being unloaded/replaced concurrently
        }
    }

    private static final ConcurrentHashMap<IBlockState, Boolean> FULL_CUBE = new ConcurrentHashMap<>();

    /** Blocks that hide what's behind them: opaque cubes, plus (option) solid blocks whose model is a full cube. */
    public static boolean occludes(IBlockState state) {
        if (state.isOpaqueCube()) {
            return true;
        }
        if (!SimplifyConfig.OCCLUSION.fullCubesOcclude || state.getMaterial() == Material.AIR) {
            return false;
        }
        Boolean b = FULL_CUBE.get(state);
        if (b == null) {
            b = modelIsFullCube(state);
            FULL_CUBE.put(state, b);
        }
        return b;
    }

    /** Solid render layer, normal model, and a quad covering each of the six faces completely. */
    private static boolean modelIsFullCube(IBlockState state) {
        try {
            if (state.getRenderType() != EnumBlockRenderType.MODEL || state.getBlock().getRenderLayer() != BlockRenderLayer.SOLID
                    || !state.isFullCube() || !state.getMaterial().isOpaque()) {
                return false;
            }
            IBakedModel model = Minecraft.getMinecraft().getBlockRendererDispatcher().getModelForState(state);
            if (model == null || model.isBuiltInRenderer()) {
                return false;
            }
            for (EnumFacing face : EnumFacing.values()) {
                boolean covered = false;
                for (BakedQuad q : model.getQuads(state, face, 0L)) {
                    if (coversFace(q.getVertexData(), face)) {
                        covered = true;
                        break;
                    }
                }
                if (!covered) {
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean coversFace(int[] data, EnumFacing face) {
        if (data.length < 12) {
            return false;
        }
        int stride = data.length / 4;
        int a = face.getAxis() == EnumFacing.Axis.X ? 1 : 0; // the two axes in the face's plane
        int b = face.getAxis() == EnumFacing.Axis.Z ? 1 : 2;
        float minA = 9, maxA = -9, minB = 9, maxB = -9;
        for (int v = 0; v < 4; v++) {
            float pa = Float.intBitsToFloat(data[v * stride + a]);
            float pb = Float.intBitsToFloat(data[v * stride + b]);
            minA = Math.min(minA, pa);
            maxA = Math.max(maxA, pa);
            minB = Math.min(minB, pb);
            maxB = Math.max(maxB, pb);
        }
        return minA <= 0.001f && maxA >= 0.999f && minB <= 0.001f && maxB >= 0.999f;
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
        FULL_CUBE.clear();
    }

    private OpacityCache() {
    }
}
