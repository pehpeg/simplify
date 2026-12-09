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
        public final int visits, hiddenSections;
        public final float ms;

        Result(int bx0, int by0, int bz0, int bx1, int by1, int bz1, int x0, int y0, int z0, int x1, int y1, int z1,
               int sx0, int sy0, int sz0, int nsx, int nsy, int nsz, boolean[] touched, int visits, float ms) {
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
        int state(int sx, int sy, int sz) {
            int ix = sx - sx0, iy = sy - sy0, iz = sz - sz0;
            if (ix < 0 || iy < 0 || iz < 0 || ix >= nsx || iy >= nsy || iz >= nsz || !fullyInside(sx, sy, sz)) {
                return -1;
            }
            return touched[(ix * nsy + iy) * nsz + iz] ? 1 : 0;
        }
    }

    private long[] visited = new long[0];
    private int[] queue = new int[1 << 16];

    /** Fill from the camera box out to {@code radius} blocks around it. Culling thread only. */
    Result compute(WorldClient w, int bx0, int by0, int bz0, int bx1, int by1, int bz1, int radius) {
        long t0 = System.nanoTime();
        by0 = Math.max(0, Math.min(255, by0));
        by1 = Math.max(by0, Math.min(255, by1));
        final int x0 = bx0 - radius, x1 = bx1 + radius, z0 = bz0 - radius, z1 = bz1 + radius;
        final int y0 = Math.max(0, by0 - radius), y1 = Math.min(255, by1 + radius);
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
        return new Result(bx0, by0, bz0, bx1, by1, bz1, x0, y0, z0, x1, y1, z1, sx0, sy0, sz0, nsx, nsy, nsz, touched,
                visits, (System.nanoTime() - t0) / 1e6f);
    }
}
