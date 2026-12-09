package com.simplify.client.cull;

import net.minecraft.client.multiplayer.WorldClient;

/**
 * Exact "can anything here be seen at all" test for everything near the camera, without rays.
 *
 * Flood-fills outward from the camera through every block you can see through (air, glass, leaves, water...), only
 * ever stepping AWAY from the camera on each axis. A straight line of sight never turns back on any axis, so every
 * block face you could possibly see is next to a filled block. A section that the fill never touches (or touches
 * only through an opaque wall) cannot show anything: it is hidden, exactly, with no tolerance to go stale.
 *
 * The fill starts from a box of possible camera positions (around the camera, stretched along the direction of
 * travel) instead of a single block, and the "away from the camera" rule uses the box. So one result stays valid
 * for any camera position inside that box: moving doesn't invalidate it, it is just recomputed (in the background)
 * before the camera leaves the box.
 */
public final class VisibilityFlood {

    /** One finished fill. Immutable once published. */
    public static final class Result {
        public final int bx0, by0, bz0, bx1, by1, bz1;  // camera box (block coordinates, inclusive)
        final int x0, y0, z0, x1, y1, z1;        // filled cube (inclusive)
        final int sx0, sy0, sz0, nsx, nsy, nsz;  // section grid over the cube
        final boolean[] touched;                 // per section: a filled block is in it or right next to it
        /**
         * Per face of the filled cube (-x,+x,-y,+y,-z,+z): which boundary blocks the fill reached, as summed-area
         * tables. Every line of sight that leaves the cube leaves through a reached boundary block.
         */
        final int[][] faceSat;
        final int[] faceW, faceH;
        /** Sections (beyond / partly beyond the cube) that no line of sight can reach. Culling thread fills it. */
        volatile it.unimi.dsi.fastutil.longs.LongOpenHashSet farHidden = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        Object farFor; // which section list farHidden was computed for
        public volatile int farHiddenCount;
        public final int visits, hiddenSections;
        public final float ms;

        Result(int bx0, int by0, int bz0, int bx1, int by1, int bz1, int x0, int y0, int z0, int x1, int y1, int z1,
               int sx0, int sy0, int sz0, int nsx, int nsy, int nsz, boolean[] touched, int[][] faceSat, int[] faceW,
               int[] faceH, int visits, float ms) {
            this.faceSat = faceSat;
            this.faceW = faceW;
            this.faceH = faceH;
            this.bx0 = bx0;
            this.by0 = by0;
            this.bz0 = bz0;
            this.bx1 = bx1;
            this.by1 = by1;
            this.bz1 = bz1;
            this.x0 = x0;
            this.y0 = y0;
            this.z0 = z0;
            this.x1 = x1;
            this.y1 = y1;
            this.z1 = z1;
            this.sx0 = sx0;
            this.sy0 = sy0;
            this.sz0 = sz0;
            this.nsx = nsx;
            this.nsy = nsy;
            this.nsz = nsz;
            this.touched = touched;
            this.visits = visits;
            this.ms = ms;
            int h = 0;
            for (int sx = 0; sx < nsx; sx++) {
                for (int sy = 0; sy < nsy; sy++) {
                    for (int sz = 0; sz < nsz; sz++) {
                        if (fullyInside(sx0 + sx, sy0 + sy, sz0 + sz) && !touched[(sx * nsy + sy) * nsz + sz]) {
                            h++;
                        }
                    }
                }
            }
            this.hiddenSections = h;
        }

        /** Is this camera block inside the box the fill was made for? */
        boolean covers(int cx, int cy, int cz) {
            return cx >= bx0 && cx <= bx1 && cy >= by0 && cy <= by1 && cz >= bz0 && cz <= bz1;
        }

        /** Is the camera block at least {@code margin} blocks inside the box (else it's time for a new fill)? */
        boolean coversWithMargin(int cx, int cy, int cz, int margin) {
            return cx >= bx0 + margin && cx <= bx1 - margin && cy >= by0 + margin && cy <= by1 - margin
                    && cz >= bz0 + margin && cz <= bz1 - margin;
        }

        private boolean fullyInside(int sx, int sy, int sz) {
            return sx * 16 >= x0 && sx * 16 + 15 <= x1 && sz * 16 >= z0 && sz * 16 + 15 <= z1
                    && (sy * 16 >= y0 || y0 == 0) && (sy * 16 + 15 <= y1 || y1 == 255);
        }

        /** 0 = hidden for sure, 1 = possibly visible, -1 = outside what the fill covers (ask the rays). */
        int state(int sx, int sy, int sz, long key) {
            int ix = sx - sx0, iy = sy - sy0, iz = sz - sz0;
            if (ix < 0 || iy < 0 || iz < 0 || ix >= nsx || iy >= nsy || iz >= nsz || !fullyInside(sx, sy, sz)) {
                return farHidden.contains(key) ? 0 : -1;
            }
            return touched[(ix * nsy + iy) * nsz + iz] ? 1 : 0;
        }

        private int sat(int f, int a0, int b0, int a1, int b1) {
            int w = faceW[f], h = faceH[f];
            a0 = Math.max(0, a0);
            b0 = Math.max(0, b0);
            a1 = Math.min(h - 1, a1);
            b1 = Math.min(w - 1, b1);
            if (a0 > a1 || b0 > b1) {
                return 0;
            }
            int[] s = faceSat[f];
            int W = w + 1;
            return s[(a1 + 1) * W + b1 + 1] - s[a0 * W + b1 + 1] - s[(a1 + 1) * W + b0] + s[a0 * W + b0];
        }

        /**
         * Can any line of sight from the camera box reach this box [lo, hi) (block coordinates), given the fill?
         * Its part inside the cube: the fill's per-section marks say. Outside: a line of sight to it leaves the cube
         * through a reached boundary block; where it crosses each face lies in the hull of where the
         * corner-to-corner lines cross (the projection is monotone in both ends).
         */
        boolean farVisible(double lx, double ly, double lz, double hx, double hy, double hz, int sx, int sy, int sz) {
            int ix = sx - sx0, iy = sy - sy0, iz = sz - sz0;
            if (ix >= 0 && iy >= 0 && iz >= 0 && ix < nsx && iy < nsy && iz < nsz && touched[(ix * nsy + iy) * nsz + iz]) {
                return true; // its part inside the cube can be seen
            }
            double[] cb = {bx0, by0, bz0, bx1 + 1, by1 + 1, bz1 + 1};
            double[] tb = {lx, ly, lz, hx, hy, hz};
            double[] plane = {x0, x1 + 1, y0, y1 + 1, z0, z1 + 1};
            int[] origin = {x0, y0, z0};
            double[] cp = new double[3], tp = new double[3];
            for (int f = 0; f < 6; f++) {
                int ax = f >> 1;
                boolean max = (f & 1) == 1;
                double P = plane[f];
                int crossing = 0;
                for (int t = 0; t < 2; t++) {
                    double tv = tb[t == 0 ? ax : ax + 3];
                    if (max ? tv > P : tv < P) {
                        crossing++;
                    }
                }
                if (crossing == 0) {
                    continue;
                }
                if (ax == 1 && ((!max && P <= 0) || (max && P >= 256))) {
                    continue; // below the world / above build height: nothing to see through
                }
                int ua = ax == 0 ? 1 : 0, ub = ax == 2 ? 1 : 2; // the face's two axes (rows ua, cols ub)
                int a0, a1, b0, b1;
                if (crossing < 2) {
                    a0 = b0 = Integer.MIN_VALUE / 2;
                    a1 = b1 = Integer.MAX_VALUE / 2; // some lines leave elsewhere: the whole face
                } else {
                    double minA = Double.MAX_VALUE, maxA = -Double.MAX_VALUE, minB = Double.MAX_VALUE, maxB = -Double.MAX_VALUE;
                    for (int c = 0; c < 8; c++) {
                        cp[0] = cb[(c & 1) == 0 ? 0 : 3];
                        cp[1] = cb[(c & 2) == 0 ? 1 : 4];
                        cp[2] = cb[(c & 4) == 0 ? 2 : 5];
                        for (int t = 0; t < 8; t++) {
                            tp[0] = tb[(t & 1) == 0 ? 0 : 3];
                            tp[1] = tb[(t & 2) == 0 ? 1 : 4];
                            tp[2] = tb[(t & 4) == 0 ? 2 : 5];
                            double lam = (P - cp[ax]) / (tp[ax] - cp[ax]);
                            double pa = cp[ua] + (tp[ua] - cp[ua]) * lam, pb = cp[ub] + (tp[ub] - cp[ub]) * lam;
                            minA = Math.min(minA, pa);
                            maxA = Math.max(maxA, pa);
                            minB = Math.min(minB, pb);
                            maxB = Math.max(maxB, pb);
                        }
                    }
                    a0 = (int) Math.floor(minA) - origin[ua] - 1;
                    a1 = (int) Math.floor(maxA) - origin[ua] + 1;
                    b0 = (int) Math.floor(minB) - origin[ub] - 1;
                    b1 = (int) Math.floor(maxB) - origin[ub] + 1;
                }
                if (sat(f, a0, b0, a1, b1) > 0) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Culling thread: decide every section of {@code secs} that isn't fully inside the cube. */
    static void computeFar(Result r, OcclusionCuller.KeyedTargets secs) {
        it.unimi.dsi.fastutil.longs.LongOpenHashSet far = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        if (secs != null) {
            for (int i = 0; i < secs.size; i++) {
                long key = secs.keys[i];
                int sx = (int) TerrainCuller.centerX(key) >> 4, sy = (int) TerrainCuller.centerY(key) >> 4,
                        sz = (int) TerrainCuller.centerZ(key) >> 4;
                if (r.state(sx, sy, sz, Long.MIN_VALUE) != -1) {
                    continue; // fully inside: the fill itself decides
                }
                if (!r.farVisible(sx * 16, sy * 16, sz * 16, sx * 16 + 16, sy * 16 + 16, sz * 16 + 16, sx, sy, sz)) {
                    far.add(key);
                }
            }
        }
        r.farHidden = far;
        r.farHiddenCount = far.size();
        r.farFor = secs;
    }

    private long[] visited = new long[0];
    private int[] queue = new int[1 << 16];

    /** Fill from the camera box out to {@code radius} blocks around it. Culling thread only. */
    Result compute(WorldClient w, int bx0, int by0, int bz0, int bx1, int by1, int bz1, int radius) {
        long t0 = System.nanoTime();
        by0 = Math.max(0, Math.min(255, by0));
        by1 = Math.max(by0, Math.min(255, by1));
        final int x0 = bx0 - radius, x1 = bx1 + radius, z0 = bz0 - radius, z1 = bz1 + radius;
        // Down: all the way to bedrock (flying high, everything underground is still covered). Up: only a little
        // above the camera - above you the fill could only climb through open sky (costly, and it would hide
        // nothing); sections higher up are decided through the cube's top face.
        final int y0 = 0, y1 = Math.min(255, by1 + 24);
        final int dx = x1 - x0 + 1, dy = y1 - y0 + 1, dz = z1 - z0 + 1;
        final int n = dx * dy * dz;
        int words = (n + 63) >>> 6;
        if (visited.length < words) {
            visited = new long[words];
        } else {
            java.util.Arrays.fill(visited, 0, words, 0L);
        }
        final int sx0 = x0 >> 4, sy0 = y0 >> 4, sz0 = z0 >> 4;
        final int nsx = (x1 >> 4) - sx0 + 1, nsy = (y1 >> 4) - sy0 + 1, nsz = (z1 >> 4) - sz0 + 1;
        boolean[] touched = new boolean[nsx * nsy * nsz];

        // reached boundary blocks per face: -x,+x (rows y, cols z), -y,+y (rows x, cols z), -z,+z (rows x, cols y)
        int[] faceW = {dz, dz, dz, dz, dy, dy}, faceH = {dy, dy, dx, dx, dx, dx};
        byte[][] face = new byte[6][];
        for (int f = 0; f < 6; f++) {
            face[f] = new byte[faceW[f] * faceH[f]];
        }
        int head = 0, tail = 0, visits = 0;
        // seeds: every block of the camera box you can be in (not inside a solid block)
        for (int x = bx0; x <= bx1; x++) {
            for (int y = by0; y <= by1; y++) {
                for (int z = bz0; z <= bz1; z++) {
                    if (OpacityCache.isOpaque(w, x, y, z)) {
                        continue;
                    }
                    int i = ((x - x0) * dy + (y - y0)) * dz + (z - z0);
                    visited[i >>> 6] |= 1L << (i & 63);
                    if (tail == queue.length) {
                        queue = java.util.Arrays.copyOf(queue, queue.length * 2);
                    }
                    queue[tail++] = i;
                }
            }
        }

        if (tail == 0) {
            return null; // camera box entirely inside solid blocks: no answer (everything stays visible)
        }
        int csx = Integer.MIN_VALUE, csy = 0, csz = 0;
        OpacityCache.Section sec = OpacityCache.EMPTY;
        final int dydz = dy * dz;
        while (head < tail) {
            int i = queue[head++];
            visits++;
            int lx = i / dydz, rem = i - lx * dydz, ly = rem / dz, lz = rem - ly * dz;
            int x = lx + x0, y = ly + y0, z = lz + z0;
            if (lx == 0) face[0][ly * dz + lz] = 1;
            if (lx == dx - 1) face[1][ly * dz + lz] = 1;
            if (ly == 0) face[2][lx * dz + lz] = 1;
            if (ly == dy - 1) face[3][lx * dz + lz] = 1;
            if (lz == 0) face[4][lx * dy + ly] = 1;
            if (lz == dz - 1) face[5][lx * dy + ly] = 1;

            // this block, and the blocks right next to it, belong to sections whose faces can be seen from here
            int sx = (x >> 4) - sx0, sy = (y >> 4) - sy0, sz = (z >> 4) - sz0;
            touched[(sx * nsy + sy) * nsz + sz] = true;
            int bx = x & 15, by = y & 15, bz = z & 15;
            if (bx == 0 && sx > 0) touched[((sx - 1) * nsy + sy) * nsz + sz] = true;
            if (bx == 15 && sx < nsx - 1) touched[((sx + 1) * nsy + sy) * nsz + sz] = true;
            if (by == 0 && sy > 0) touched[(sx * nsy + sy - 1) * nsz + sz] = true;
            if (by == 15 && sy < nsy - 1) touched[(sx * nsy + sy + 1) * nsz + sz] = true;
            if (bz == 0 && sz > 0) touched[(sx * nsy + sy) * nsz + sz - 1] = true;
            if (bz == 15 && sz < nsz - 1) touched[(sx * nsy + sy) * nsz + sz + 1] = true;

            // step away from the camera box only (inside the box's range on an axis: both ways)
            for (int d = 0; d < 6; d++) {
                int ax = d >> 1, s = (d & 1) == 0 ? 1 : -1;
                int nx = x, ny = y, nz = z;
                if (ax == 0) {
                    if ((s > 0 && x < bx0) || (s < 0 && x > bx1)) continue;
                    nx += s;
                    if (nx < x0 || nx > x1) continue;
                } else if (ax == 1) {
                    if ((s > 0 && y < by0) || (s < 0 && y > by1)) continue;
                    ny += s;
                    if (ny < y0 || ny > y1) continue;
                } else {
                    if ((s > 0 && z < bz0) || (s < 0 && z > bz1)) continue;
                    nz += s;
                    if (nz < z0 || nz > z1) continue;
                }
                int j = ((nx - x0) * dy + (ny - y0)) * dz + (nz - z0);
                if ((visited[j >>> 6] & (1L << (j & 63))) != 0) {
                    continue;
                }
                visited[j >>> 6] |= 1L << (j & 63);
                // can we see through it?
                int qx = nx >> 4, qy = ny >> 4, qz = nz >> 4;
                if (qx != csx || qy != csy || qz != csz) {
                    csx = qx;
                    csy = qy;
                    csz = qz;
                    sec = OpacityCache.get(w, qx, qy, qz);
                }
                if (sec.opaque(nx, ny, nz)) {
                    continue; // a wall: its face is seen from here (the section is already marked), but not past it
                }
                if (tail == queue.length) {
                    if (head > queue.length / 2) {
                        System.arraycopy(queue, head, queue, 0, tail - head);
                        tail -= head;
                        head = 0;
                    } else {
                        queue = java.util.Arrays.copyOf(queue, queue.length * 2);
                    }
                }
                queue[tail++] = j;
            }
        }
        if (queue.length > (1 << 22)) {
            queue = new int[1 << 16]; // don't keep a huge buffer after an open-sky fill
        }
        int[][] sat = new int[6][];
        for (int f = 0; f < 6; f++) {
            int fw = faceW[f], fh = faceH[f], W = fw + 1;
            int[] st = new int[(fh + 1) * W];
            byte[] b = face[f];
            for (int a = 0; a < fh; a++) {
                int row = 0;
                for (int c = 0; c < fw; c++) {
                    row += b[a * fw + c];
                    st[(a + 1) * W + c + 1] = st[a * W + c + 1] + row;
                }
            }
            sat[f] = st;
        }
        return new Result(bx0, by0, bz0, bx1, by1, bz1, x0, y0, z0, x1, y1, z1, sx0, sy0, sz0, nsx, nsy, nsz, touched,
                sat, faceW, faceH, visits, (System.nanoTime() - t0) / 1e6f);
    }
}
