package com.simplify.client.cull;

import it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.multiplayer.WorldClient;

/**
 * A software "depth cube map" of everything around one camera point, drawn from the terrain itself, and the
 * sections it proves hidden. Cost per pass does not depend on how many sections are tested, so it can be redone
 * many times a second while moving.
 *
 * <p><b>Why it never hides something you can see.</b> Occluders are the opaque blocks <i>shrunk</i> by
 * {@code r} blocks (a block counts only if every block within r of it is opaque). If any line of sight from a camera
 * point C' to a point X exists, then around the line from C to X (|C - C'| = drift) there is a tube of radius
 * r - drift with no shrunk occluder in it (each of its points is within drift of a point of the clear line, which is
 * r away from any shrunk occluder). The map is sampled 8 x 8 times per pixel, so some sample ray lies within
 * s (the sample spacing, radians) of X's direction; up to X's distance D it stays inside the tube as long as
 * D * s < r - drift, so it reaches past X unblocked. A pixel only counts as covered (with a depth) when <i>every</i>
 * sample in it hits an occluder no further than that depth. So a box is only reported hidden when no sample near it
 * can pass: each hidden section stores the drift it tolerates, {@code r - D * s}.
 */
public final class OccluderMap {

    public static final int N = 64;             // pixels per cube face side
    public static final int S = N * 8;          // samples per side
    static final double SPACING = 2.0 / S * 1.02; // max angle between neighbouring samples (radians), with a margin
    private static final float EPS_Z = 0.05f;

    /** One finished map: where from, and what it hides (section key -> camera drift it tolerates). */
    public static final class Result {
        public final double cx, cy, cz;
        public final Long2FloatOpenHashMap hidden;
        public final int stamp;
        public final float ms;
        public final int quads, occluderSections, tested;

        Result(double cx, double cy, double cz, Long2FloatOpenHashMap hidden, int stamp, float ms, int quads, int occ, int tested) {
            this.cx = cx;
            this.cy = cy;
            this.cz = cz;
            this.hidden = hidden;
            this.stamp = stamp;
            this.ms = ms;
            this.quads = quads;
            this.occluderSections = occ;
            this.tested = tested;
        }

        /** Hidden from a camera at (x,y,z)? */
        public boolean hides(long key, double x, double y, double z) {
            float d = hidden.get(key);
            if (d <= 0) {
                return false;
            }
            double dx = x - cx, dy = y - cy, dz = z - cz;
            return dx * dx + dy * dy + dz * dz <= (double) d * d;
        }

        public float tolerance(long key) {
            return hidden.get(key);
        }
    }

    // ------------------------------------------------------------------ per-section occluder quads (cached)

    private static final class Quads {
        final OpacityCache.Section[] deps;
        final int[] q; // packed: dir(3) plane(5) a0(4) alen-1(4) b0(4) blen-1(4)
        final int n;

        Quads(OpacityCache.Section[] deps, int[] q, int n) {
            this.deps = deps;
            this.q = q;
            this.n = n;
        }
    }

    private final Long2ObjectOpenHashMap<Quads> cache = new Long2ObjectOpenHashMap<>();
    private int erosion = 2;

    // ------------------------------------------------------------------ the map

    /** Per sample: nearest occluder hit (upper bound). Per pixel: the farthest of its 64 samples (kept up to date lazily). */
    private final float[] sd = new float[6 * S * S];
    private final float[] zFull = new float[6 * N * N];
    private final boolean[] pDirty = new boolean[6 * N * N];
    private int[] dirtyList = new int[1024];
    private int dirtyCount;

    /** Bring the per-pixel values up to date (they only ever get nearer, so a stale value is just less useful, never wrong). */
    private void flush() {
        for (int k = 0; k < dirtyCount; k++) {
            int p = dirtyList[k];
            pDirty[p] = false;
            int f = p / (N * N), rem = p - f * N * N, py = rem / N, px = rem - py * N;
            int b = f * S * S + (py << 3) * S + (px << 3);
            float m = 0;
            for (int r = 0; r < 8; r++) {
                int o = b + r * S;
                for (int c = 0; c < 8; c++) {
                    float v = sd[o + c];
                    if (v > m) {
                        m = v;
                    }
                }
            }
            zFull[p] = m;
        }
        dirtyCount = 0;
    }

    /**
     * Build the map from (cx,cy,cz) with occluders out to {@code range} blocks, then test the given sections.
     * Returns null if it can't (camera inside a block).
     */
    public Result compute(WorldClient w, double cx, double cy, double cz, double range, int r, OcclusionCuller.KeyedTargets secs, int stamp) {
        return compute((sx, sy, sz) -> OpacityCache.get(w, sx, sy, sz), cx, cy, cz, range, r, secs, stamp);
    }

    interface Sections {
        OpacityCache.Section get(int sx, int sy, int sz);
    }

    Result compute(Sections w, double cx, double cy, double cz, double range, int r, OcclusionCuller.KeyedTargets secs, int stamp) {
        long t0 = System.nanoTime();
        if (r != erosion) {
            cache.clear();
            erosion = r;
        }
        int fcx = OcclusionCuller.floor(cx), fcy = OcclusionCuller.floor(cy), fcz = OcclusionCuller.floor(cz);
        if (fcy >= 0 && fcy < 256 && w.get(fcx >> 4, fcy >> 4, fcz >> 4).opaque(fcx, fcy, fcz)) {
            return null;
        }
        java.util.Arrays.fill(sd, Float.POSITIVE_INFINITY);
        java.util.Arrays.fill(zFull, Float.POSITIVE_INFINITY);
        java.util.Arrays.fill(pDirty, false);
        dirtyCount = 0;

        int csx = OcclusionCuller.floor(cx) >> 4, csz = OcclusionCuller.floor(cz) >> 4;
        int rs = (int) Math.ceil(range / 16.0);
        int gw = 2 * rs + 3; // section grid incl. one ring of neighbours for the shrinking
        int gx0 = csx - rs - 1, gz0 = csz - rs - 1;
        OpacityCache.Section[] grid = new OpacityCache.Section[gw * gw * 18]; // y: -1..16
        for (int ix = 0; ix < gw; ix++) {
            for (int iz = 0; iz < gw; iz++) {
                for (int iy = 0; iy < 18; iy++) {
                    int sy = iy - 1;
                    grid[(ix * gw + iz) * 18 + iy] = sy < 0 || sy > 15 ? OpacityCache.EMPTY : w.get(gx0 + ix, sy, gz0 + iz);
                }
            }
        }

        // occluder sections, nearest first (closer occluders first make the per-pixel merge tighter)
        int count = 0;
        long[] order = new long[(2 * rs + 1) * (2 * rs + 1) * 16];
        double r2 = (range + 14) * (range + 14);
        for (int dx = -rs; dx <= rs; dx++) {
            for (int dz = -rs; dz <= rs; dz++) {
                for (int sy = 0; sy < 16; sy++) {
                    double mx = (csx + dx) * 16 + 8 - cx, my = sy * 16 + 8 - cy, mz = (csz + dz) * 16 + 8 - cz;
                    double d2 = mx * mx + my * my + mz * mz;
                    if (d2 > r2) {
                        continue;
                    }
                    long d = Math.min((long) Math.sqrt(d2 * 16), 0xFFFFFFL);
                    order[count++] = (d << 24) | ((long) (dx + rs) << 12) | ((long) (dz + rs) << 4) | sy;
                }
            }
        }
        java.util.Arrays.sort(order, 0, count);
        int quadsDrawn = 0, occSections = 0;
        OpacityCache.Section[] deps = new OpacityCache.Section[27];
        double[] vx = new double[4], vy = new double[4], vz = new double[4];
        for (int k = 0; k < count; k++) {
            long o = order[k];
            int dx = (int) ((o >>> 12) & 0xFFF) - rs, dz = (int) ((o >>> 4) & 0xFF) - rs, sy = (int) (o & 15);
            int sx = csx + dx, sz = csz + dz;
            int gx = sx - gx0, gz = sz - gz0, gy = sy + 1;
            OpacityCache.Section center = grid[(gx * gw + gz) * 18 + gy];
            if (center.bits == null) {
                continue; // nothing opaque: no occluders
            }
            int di = 0;
            for (int ax = -1; ax <= 1; ax++) {
                for (int ay = -1; ay <= 1; ay++) {
                    for (int az = -1; az <= 1; az++) {
                        deps[di++] = grid[((gx + ax) * gw + gz + az) * 18 + gy + ay];
                    }
                }
            }
            long key = OpacityCache.key(sx, sy, sz);
            Quads qs = cache.get(key);
            if (qs == null || !sameDeps(qs.deps, deps)) {
                qs = build(deps, r);
                cache.put(key, qs);
            }
            if (qs.n == 0) {
                continue;
            }
            int bx = sx << 4, by = sy << 4, bz = sz << 4;
            // the whole section already hidden behind what's drawn so far (drawn nearest first): its surfaces can't add anything
            double qx = Math.max(Math.max(bx - cx, 0), cx - bx - 16), qy = Math.max(Math.max(by - cy, 0), cy - by - 16),
                    qz = Math.max(Math.max(bz - cz, 0), cz - bz - 16);
            double near = Math.sqrt(qx * qx + qy * qy + qz * qz);
            flush();
            if (near > 4 && boxHidden(bx - cx, by - cy, bz - cz, bx + 16 - cx, by + 16 - cy, bz + 16 - cz, (float) near)) {
                continue;
            }
            occSections++;
            for (int i = 0; i < qs.n; i++) {
                int p = qs.q[i];
                int dir = p >>> 21, plane = (p >>> 16) & 31, a0 = (p >>> 12) & 15, al = ((p >>> 8) & 15) + 1, b0 = (p >>> 4) & 15, bl = (p & 15) + 1;
                // dir: 0 -x, 1 +x, 2 -y, 3 +y, 4 -z, 5 +z (the side of the block the face is on)
                int axis = dir >> 1;
                double pc = (axis == 0 ? bx : axis == 1 ? by : bz) + plane;
                double camA = axis == 0 ? cx : axis == 1 ? cy : cz;
                // visible only from the side it faces
                if ((dir & 1) == 1 ? camA <= pc : camA >= pc) {
                    continue;
                }
                // in-plane axes: x-faces (y, z), y-faces (x, z), z-faces (x, y); a = first, b = second
                for (int c = 0; c < 4; c++) {
                    double ua = a0 + ((c == 1 || c == 2) ? al : 0), ub = b0 + (c >= 2 ? bl : 0);
                    if (axis == 0) {
                        vx[c] = pc - cx;
                        vy[c] = by + ua - cy;
                        vz[c] = bz + ub - cz;
                    } else if (axis == 1) {
                        vx[c] = bx + ua - cx;
                        vy[c] = pc - cy;
                        vz[c] = bz + ub - cz;
                    } else {
                        vx[c] = bx + ua - cx;
                        vy[c] = by + ub - cy;
                        vz[c] = pc - cz;
                    }
                }
                float depth = 0;
                double lx = Double.MAX_VALUE, ly = Double.MAX_VALUE, lz = Double.MAX_VALUE, hx = -Double.MAX_VALUE, hy = -Double.MAX_VALUE, hz = -Double.MAX_VALUE;
                for (int c = 0; c < 4; c++) {
                    depth = (float) Math.max(depth, Math.sqrt(vx[c] * vx[c] + vy[c] * vy[c] + vz[c] * vz[c]));
                    lx = Math.min(lx, vx[c]);
                    hx = Math.max(hx, vx[c]);
                    ly = Math.min(ly, vy[c]);
                    hy = Math.max(hy, vy[c]);
                    lz = Math.min(lz, vz[c]);
                    hz = Math.max(hz, vz[c]);
                }
                double nx = Math.max(Math.max(lx, 0), -hx), ny = Math.max(Math.max(ly, 0), -hy), nz = Math.max(Math.max(lz, 0), -hz);
                drawQuad(vx, vy, vz, depth * 1.0001f + 0.001f, (float) Math.sqrt(nx * nx + ny * ny + nz * nz));
                quadsDrawn++;
            }
        }
        if (cache.size() > 20000) {
            cache.clear();
        }

        flush();
        // test the sections
        Long2FloatOpenHashMap hidden = new Long2FloatOpenHashMap();
        hidden.defaultReturnValue(-1f);
        int tested = 0;
        if (secs != null) {
            double[] b = secs.boxes;
            for (int i = 0; i < secs.size; i++) {
                int o = i * 6;
                double x0 = b[o] - 0.5, y0 = b[o + 1] - 0.5, z0 = b[o + 2] - 0.5, x1 = b[o + 3] + 0.5, y1 = b[o + 4] + 0.5, z1 = b[o + 5] + 0.5;
                double qx = Math.max(Math.max(x0 - cx, 0), cx - x1), qy = Math.max(Math.max(y0 - cy, 0), cy - y1), qz = Math.max(Math.max(z0 - cz, 0), cz - z1);
                double near = Math.sqrt(qx * qx + qy * qy + qz * qz);
                if (near < 6) {
                    continue;
                }
                double fx = Math.max(Math.abs(x0 - cx), Math.abs(x1 - cx)), fy = Math.max(Math.abs(y0 - cy), Math.abs(y1 - cy)),
                        fz = Math.max(Math.abs(z0 - cz), Math.abs(z1 - cz));
                // (the finer test looks at blocks anywhere in the section: measure from its whole cube)
                double kx = TerrainCuller.centerX(secs.keys[i]) - 8, ky = TerrainCuller.centerY(secs.keys[i]) - 8, kz = TerrainCuller.centerZ(secs.keys[i]) - 8;
                fx = Math.max(fx, Math.max(Math.abs(kx - 1 - cx), Math.abs(kx + 17 - cx)));
                fy = Math.max(fy, Math.max(Math.abs(ky - 1 - cy), Math.abs(ky + 17 - cy)));
                fz = Math.max(fz, Math.max(Math.abs(kz - 1 - cz), Math.abs(kz + 17 - cz)));
                double far = Math.sqrt(fx * fx + fy * fy + fz * fz);
                double tol = r - far * SPACING - 0.05;
                if (r == 0) {
                    tol = 1; // strict mode: exact blocks, no safety margin; kept until a newer map says otherwise
                } else if (tol <= 0.05) {
                    continue;
                }
                tested++;
                if (boxHidden(x0 - cx, y0 - cy, z0 - cz, x1 - cx, y1 - cy, z1 - cz, (float) near)
                        || partsHidden(w, secs.keys[i], cx, cy, cz)) {
                    hidden.put(secs.keys[i], (float) tol);
                }
            }
        }
        return new Result(cx, cy, cz, hidden, stamp, (System.nanoTime() - t0) / 1e6f, quadsDrawn, occSections, tested);
    }

    private final int[] cand = new int[256]; // [y][z] rows of 16 bits: blocks that may show something

    private static int air16(OpacityCache.Section s, int y, int z) {
        long[] a = s.air;
        if (a == null) {
            return 0;
        }
        return (int) ((a[(y << 2) | (z >> 2)] >>> ((z & 3) << 4)) & 0xFFFF);
    }

    /**
     * Finer test for a section whose whole box isn't covered: only the blocks that can show anything (opaque blocks
     * next to a see-through block, and see-through blocks that aren't air), in 4x4x4 groups, each by its tight box.
     */
    private boolean partsHidden(Sections w, long key, double cx, double cy, double cz) {
        int sx = (int) TerrainCuller.centerX(key) >> 4, sy = (int) TerrainCuller.centerY(key) >> 4, sz = (int) TerrainCuller.centerZ(key) >> 4;
        if (sy < 0 || sy > 15) {
            return false;
        }
        OpacityCache.Section c = w.get(sx, sy, sz);
        OpacityCache.Section xm = w.get(sx - 1, sy, sz), xp = w.get(sx + 1, sy, sz);
        OpacityCache.Section ym = sy > 0 ? w.get(sx, sy - 1, sz) : OpacityCache.EMPTY, yp = sy < 15 ? w.get(sx, sy + 1, sz) : OpacityCache.EMPTY;
        OpacityCache.Section zm = w.get(sx, sy, sz - 1), zp = w.get(sx, sy, sz + 1);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                int o = row16(c, y, z);
                int see = ~o & 0xFFFF & ~air16(c, y, z);
                int ox = ((o << 1) | (row16(xm, y, z) >>> 15)) & ((o >>> 1) | ((row16(xp, y, z) & 1) << 15));
                int oy = (y > 0 ? row16(c, y - 1, z) : row16(ym, 15, z)) & (y < 15 ? row16(c, y + 1, z) : row16(yp, 0, z));
                int oz = (z > 0 ? row16(c, y, z - 1) : row16(zm, y, 15)) & (z < 15 ? row16(c, y, z + 1) : row16(zp, y, 0));
                int exposed = o & ~(ox & oy & oz) & 0xFFFF;
                cand[(y << 4) | z] = exposed | see;
            }
        }
        int bx = sx << 4, by = sy << 4, bz = sz << 4;
        for (int gy = 0; gy < 16; gy += 4) {
            for (int gz = 0; gz < 16; gz += 4) {
                for (int gx = 0; gx < 16; gx += 4) {
                    int lx = 99, hx = -1, ly = 99, hy = -1, lz = 99, hz = -1;
                    for (int y = gy; y < gy + 4; y++) {
                        for (int z = gz; z < gz + 4; z++) {
                            int bits = (cand[(y << 4) | z] >>> gx) & 0xF;
                            if (bits != 0) {
                                lx = Math.min(lx, gx + Integer.numberOfTrailingZeros(bits));
                                hx = Math.max(hx, gx + 31 - Integer.numberOfLeadingZeros(bits));
                                ly = Math.min(ly, y);
                                hy = Math.max(hy, y);
                                lz = Math.min(lz, z);
                                hz = Math.max(hz, z);
                            }
                        }
                    }
                    if (hx < 0) {
                        continue;
                    }
                    double x0 = bx + lx - 0.25 - cx, y0 = by + ly - 0.25 - cy, z0 = bz + lz - 0.25 - cz;
                    double x1 = bx + hx + 1.25 - cx, y1 = by + hy + 1.25 - cy, z1 = bz + hz + 1.25 - cz;
                    double qx = Math.max(Math.max(x0, 0), -x1), qy = Math.max(Math.max(y0, 0), -y1), qz = Math.max(Math.max(z0, 0), -z1);
                    double near = Math.sqrt(qx * qx + qy * qy + qz * qz);
                    if (near < 4 || !boxHidden(x0, y0, z0, x1, y1, z1, (float) near)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean sameDeps(OpacityCache.Section[] a, OpacityCache.Section[] b) {
        for (int i = 0; i < 27; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ shrinking + quads

    private static int row16(OpacityCache.Section s, int y, int z) {
        if (s.bits == null) {
            return 0;
        }
        return (int) ((s.bits[(y << 2) | (z >> 2)] >>> ((z & 3) << 4)) & 0xFFFF);
    }

    /** Shrunk opaque set of the centre section (deps[13]) as 16x16 rows of 16 bits, and its exposed faces merged into rectangles. */
    private static Quads build(OpacityCache.Section[] deps, int r) {
        final int G = 16 + 2 * r;
        final int full = (1 << G) - 1;
        int[][] g = new int[G][G]; // [y][z], bit i <-> x = i - r
        for (int y = 0; y < G; y++) {
            int by = y - r, sy = by < 0 ? 0 : (by > 15 ? 2 : 1), ly = by & 15;
            for (int z = 0; z < G; z++) {
                int bz = z - r, sz = bz < 0 ? 0 : (bz > 15 ? 2 : 1), lz = bz & 15;
                int base = sy * 3 + sz; // deps index = ax*9 + ay*3 + az
                int left = row16(deps[base], ly, lz), mid = row16(deps[9 + base], ly, lz), right = row16(deps[18 + base], ly, lz);
                long row = ((long) right << (16 + r)) | ((long) mid << r) | (left >>> (16 - r));
                g[y][z] = (int) (row & full);
            }
        }
        // shrink along x
        for (int y = 0; y < G; y++) {
            for (int z = 0; z < G; z++) {
                int v = g[y][z], e = v;
                for (int k = 1; k <= r; k++) {
                    e &= (v >>> k) & (v << k);
                }
                g[y][z] = e & full;
            }
        }
        // along z
        int[][] h = new int[G][16];
        for (int y = 0; y < G; y++) {
            for (int z = 0; z < 16; z++) {
                int e = full;
                for (int k = 0; k <= 2 * r; k++) {
                    e &= g[y][z + k];
                }
                h[y][z] = e;
            }
        }
        // along y; keep the centre 16 bits
        int[][] e = new int[16][16]; // [y][z], bit x
        boolean any = false;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                int v = full;
                for (int k = 0; k <= 2 * r; k++) {
                    v &= h[y + k][z];
                }
                e[y][z] = (v >>> r) & 0xFFFF;
                any |= e[y][z] != 0;
            }
        }
        if (!any) {
            return new Quads(deps.clone(), new int[0], 0);
        }
        // exposed faces per direction, as slices of 16 rows x 16 bits; section edges count as exposed
        int[] out = new int[256];
        int n = 0;
        int[] slice = new int[16];
        for (int dir = 0; dir < 6; dir++) {
            int axis = dir >> 1;
            boolean pos = (dir & 1) == 1;
            for (int s = 0; s < 16; s++) {
                boolean nonEmpty = false;
                for (int a = 0; a < 16; a++) {
                    int bits = 0;
                    if (axis == 0) { // slice x = s; rows a = y, bits = z
                        for (int z = 0; z < 16; z++) {
                            int row = e[a][z];
                            if ((row >>> s & 1) != 0) {
                                boolean nb = pos ? (s < 15 && (row >>> (s + 1) & 1) != 0) : (s > 0 && (row >>> (s - 1) & 1) != 0);
                                if (!nb) {
                                    bits |= 1 << z;
                                }
                            }
                        }
                    } else if (axis == 1) { // slice y = s; rows a = x, bits = z
                        for (int z = 0; z < 16; z++) {
                            if ((e[s][z] >>> a & 1) != 0) {
                                boolean nb = pos ? (s < 15 && (e[s + 1][z] >>> a & 1) != 0) : (s > 0 && (e[s - 1][z] >>> a & 1) != 0);
                                if (!nb) {
                                    bits |= 1 << z;
                                }
                            }
                        }
                    } else { // slice z = s; rows a = x, bits = y
                        for (int y = 0; y < 16; y++) {
                            if ((e[y][s] >>> a & 1) != 0) {
                                boolean nb = pos ? (s < 15 && (e[y][s + 1] >>> a & 1) != 0) : (s > 0 && (e[y][s - 1] >>> a & 1) != 0);
                                if (!nb) {
                                    bits |= 1 << y;
                                }
                            }
                        }
                    }
                    slice[a] = bits;
                    nonEmpty |= bits != 0;
                }
                if (!nonEmpty) {
                    continue;
                }
                int plane = pos ? s + 1 : s;
                // greedy rectangles: rows a, bits b
                for (int a = 0; a < 16; a++) {
                    while (slice[a] != 0) {
                        int b0 = Integer.numberOfTrailingZeros(slice[a]);
                        int run = Integer.numberOfTrailingZeros(~(slice[a] >>> b0));
                        int m = (run >= 16 ? 0xFFFF : ((1 << run) - 1)) << b0;
                        int a1 = a + 1;
                        while (a1 < 16 && (slice[a1] & m) == m) {
                            a1++;
                        }
                        for (int k = a; k < a1; k++) {
                            slice[k] &= ~m;
                        }
                        if (n == out.length) {
                            out = java.util.Arrays.copyOf(out, n * 2);
                        }
                        // stored axes: x-faces (a=y, b=z), y-faces (a=x, b=z), z-faces (a=x, b=y)
                        out[n++] = (dir << 21) | (plane << 16) | (a << 12) | ((a1 - a - 1) << 8) | (b0 << 4) | (run - 1);
                    }
                }
            }
        }
        return new Quads(deps.clone(), out, n);
    }

    // ------------------------------------------------------------------ rasterising

    // cube faces: f = 2*axis + (positive ? 1 : 0); depth axis value = sign * P[axis]; u, v = the other two axes
    private final double[] px = new double[12], py = new double[12], pz = new double[12];
    private final double[] sxBuf = new double[12], syBuf = new double[12];
    private final double[] zc = new double[4], uc = new double[4], vc = new double[4];

    private void drawQuad(double[] vx, double[] vy, double[] vz, float depth, float nearest) {
        for (int f = 0; f < 6; f++) {
            int axis = f >> 1;
            double sg = (f & 1) == 1 ? 1 : -1;
            // clip the quad against "in front of this face" (z > EPS_Z), in face coordinates
            int n = 0;
            boolean anyFront = false;
            for (int c = 0; c < 4; c++) {
                double X = vx[c], Y = vy[c], Z = vz[c];
                double z, u, v;
                if (axis == 0) {
                    z = sg * X;
                    u = Z;
                    v = Y;
                } else if (axis == 1) {
                    z = sg * Y;
                    u = X;
                    v = Z;
                } else {
                    z = sg * Z;
                    u = X;
                    v = Y;
                }
                zc[c] = z;
                uc[c] = u;
                vc[c] = v;
                anyFront |= z > EPS_Z;
            }
            if (!anyFront) {
                continue;
            }
            for (int c = 0; c < 4; c++) {
                int d = (c + 1) & 3;
                boolean in0 = zc[c] > EPS_Z, in1 = zc[d] > EPS_Z;
                if (in0) {
                    px[n] = uc[c];
                    py[n] = vc[c];
                    pz[n] = zc[c];
                    n++;
                }
                if (in0 != in1) {
                    double t = (EPS_Z - zc[c]) / (zc[d] - zc[c]);
                    px[n] = uc[c] + (uc[d] - uc[c]) * t;
                    py[n] = vc[c] + (vc[d] - vc[c]) * t;
                    pz[n] = EPS_Z;
                    n++;
                }
            }
            if (n < 3) {
                continue;
            }
            double minX = 1e9, maxX = -1e9, minY = 1e9, maxY = -1e9;
            for (int i = 0; i < n; i++) {
                double X = (px[i] / pz[i] + 1) * 0.5 * S, Y = (py[i] / pz[i] + 1) * 0.5 * S;
                sxBuf[i] = X;
                syBuf[i] = Y;
                minX = Math.min(minX, X);
                maxX = Math.max(maxX, X);
                minY = Math.min(minY, Y);
                maxY = Math.max(maxY, Y);
            }
            if (maxX < 0 || maxY < 0 || minX > S || minY > S) {
                continue;
            }
            // already covered nearer than any point of this quad: nothing to add
            int p0 = Math.max(0, (int) minX >> 3), p1 = Math.min(N - 1, (int) maxX >> 3), q0 = Math.max(0, (int) minY >> 3), q1 = Math.min(N - 1, (int) maxY >> 3);
            boolean covered = true;
            int base = f * N * N;
            for (int q = q0; q <= q1 && covered; q++) {
                for (int p = p0; p <= p1; p++) {
                    if (!(zFull[base + q * N + p] <= nearest)) {
                        covered = false;
                        break;
                    }
                }
            }
            if (covered) {
                continue;
            }
            fill(f, n, minY, maxY, depth);
        }
    }

    /** Scanline fill of the convex polygon in sxBuf/syBuf (sample units) on face f: only samples strictly inside. */
    private void fill(int f, int n, double minY, double maxY, float depth) {
        int ys0 = Math.max(0, (int) Math.ceil(minY - 0.5 + 1e-4)), ys1 = Math.min(S - 1, (int) Math.floor(maxY - 0.5 - 1e-4));
        int base = f * N * N;
        for (int ys = ys0; ys <= ys1; ys++) {
            double y = ys + 0.5;
            double xl = 1e9, xr = -1e9;
            for (int i = 0; i < n; i++) {
                int j = i + 1 == n ? 0 : i + 1;
                double y0 = syBuf[i], y1 = syBuf[j];
                if ((y0 <= y && y1 >= y) || (y1 <= y && y0 >= y)) {
                    if (y1 == y0) {
                        continue;
                    }
                    double x = sxBuf[i] + (y - y0) * (sxBuf[j] - sxBuf[i]) / (y1 - y0);
                    xl = Math.min(xl, x);
                    xr = Math.max(xr, x);
                }
            }
            if (xl > xr) {
                continue;
            }
            int xs0 = Math.max(0, (int) Math.ceil(xl - 0.5 + 1e-4)), xs1 = Math.min(S - 1, (int) Math.floor(xr - 0.5 - 1e-4));
            if (xs0 > xs1) {
                continue;
            }
            int srow = f * S * S + ys * S;
            int prow = base + (ys >> 3) * N;
            boolean changed = false;
            for (int xs = xs0; xs <= xs1; xs++) {
                if (depth < sd[srow + xs]) {
                    sd[srow + xs] = depth;
                    changed = true;
                }
            }
            if (changed) {
                for (int pxl = xs0 >> 3; pxl <= xs1 >> 3; pxl++) {
                    int p = prow + pxl;
                    if (!pDirty[p]) {
                        pDirty[p] = true;
                        if (dirtyCount == dirtyList.length) {
                            dirtyList = java.util.Arrays.copyOf(dirtyList, dirtyCount * 2);
                        }
                        dirtyList[dirtyCount++] = p;
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ testing

    /** Box relative to the camera. Hidden only if every pixel it can touch (grown by one) is covered nearer than {@code near}. */
    private boolean boxHidden(double x0, double y0, double z0, double x1, double y1, double z1, float near) {
        boolean anyFace = false;
        for (int f = 0; f < 6; f++) {
            int axis = f >> 1;
            double sg = (f & 1) == 1 ? 1 : -1;
            double minU = 1e9, maxU = -1e9, minV = 1e9, maxV = -1e9;
            int front = 0;
            for (int c = 0; c < 8; c++) {
                double X = (c & 1) == 0 ? x0 : x1, Y = (c & 2) == 0 ? y0 : y1, Z = (c & 4) == 0 ? z0 : z1;
                double z, u, v;
                if (axis == 0) {
                    z = sg * X;
                    u = Z;
                    v = Y;
                } else if (axis == 1) {
                    z = sg * Y;
                    u = X;
                    v = Z;
                } else {
                    z = sg * Z;
                    u = X;
                    v = Y;
                }
                if (z > EPS_Z) {
                    front++;
                    minU = Math.min(minU, u / z);
                    maxU = Math.max(maxU, u / z);
                    minV = Math.min(minV, v / z);
                    maxV = Math.max(maxV, v / z);
                }
            }
            if (front == 0) {
                continue;
            }
            int pu0, pu1, pv0, pv1;
            if (front < 8) {
                pu0 = 0; // reaches behind this face's plane: its projection is unbounded
                pv0 = 0;
                pu1 = N - 1;
                pv1 = N - 1;
            } else {
                pu0 = (int) Math.floor((minU + 1) * 0.5 * N) - 1;
                pu1 = (int) Math.floor((maxU + 1) * 0.5 * N) + 1;
                pv0 = (int) Math.floor((minV + 1) * 0.5 * N) - 1;
                pv1 = (int) Math.floor((maxV + 1) * 0.5 * N) + 1;
                if (pu1 < 0 || pv1 < 0 || pu0 >= N || pv0 >= N) {
                    continue;
                }
                pu0 = Math.max(0, pu0);
                pv0 = Math.max(0, pv0);
                pu1 = Math.min(N - 1, pu1);
                pv1 = Math.min(N - 1, pv1);
            }
            anyFace = true;
            int base = f * N * N;
            for (int pv = pv0; pv <= pv1; pv++) {
                int row = base + pv * N;
                for (int pu = pu0; pu <= pu1; pu++) {
                    if (!(zFull[row + pu] < near)) {
                        return false;
                    }
                }
            }
        }
        return anyFace;
    }
}
