package com.simplify.client.chunk;

import com.simplify.SimplifyConfig;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldServer;

import java.util.Comparator;
import java.util.List;

/**
 * Orders the integrated server's chunk queues so that chunks ahead of the player (movement direction when moving
 * fast, otherwise view direction) are generated and sent first. Runs on the server thread.
 */
public final class ChunkPriority {
    /** The server's "chunks still to generate/load" queue (the same list object every tick), for F3. */
    private static volatile List<?> missingQueue;

    public static void trackMissingQueue(List<?> list) {
        missingQueue = list;
    }

    /** Current length of the generation queue (racy read, display only). */
    public static int missing() {
        List<?> l = missingQueue;
        try {
            return l == null ? 0 : l.size();
        } catch (Throwable t) {
            return 0;
        }
    }

    public static boolean isActive(WorldServer world) {
        return SimplifyConfig.enabled && world != null && world.getMinecraftServer() != null
                && !world.getMinecraftServer().isDedicatedServer();
    }

    /**
     * Sorts the queue so chunks ahead come first. Scores are computed once per chunk (not once per comparison), then
     * sorted as primitives: the queue can hold thousands of chunks at high render distances.
     * Returns false if it didn't apply (the caller then uses vanilla's sort).
     */
    public static <T> boolean sortAhead(WorldServer world, List<T> list) {
        if (!isActive(world) || !SimplifyConfig.CHUNKS.prioritizeAhead || list.isEmpty() || list.size() >= (1 << 20)
                || !(list.get(0) instanceof PlayerChunkMapEntry) || world.playerEntities.isEmpty()) {
            return false;
        }
        final List<EntityPlayer> players = world.playerEntities;
        final double weight = SimplifyConfig.CHUNKS.aheadWeight;
        final int n = players.size();
        final double[] px = new double[n], pz = new double[n], dx = new double[n], dz = new double[n];
        for (int i = 0; i < n; i++) {
            EntityPlayer p = players.get(i);
            px[i] = p.posX;
            pz[i] = p.posZ;
            double mx = p.posX - p.prevPosX, mz = p.posZ - p.prevPosZ;
            double speed = Math.sqrt(mx * mx + mz * mz);
            if (speed > 0.3) { // flying/running: where you're going matters most
                dx[i] = mx / speed;
                dz[i] = mz / speed;
            } else {
                Vec3d look = p.getLookVec();
                double l = Math.sqrt(look.x * look.x + look.z * look.z);
                dx[i] = l > 1e-4 ? look.x / l : 0;
                dz[i] = l > 1e-4 ? look.z / l : 0;
            }
        }
        int size = list.size();
        long[] keyed = new long[size];
        for (int i = 0; i < size; i++) {
            double sc = score((PlayerChunkMapEntry) list.get(i), px, pz, dx, dz, weight);
            long q = (long) Math.min(sc * 16.0, (double) (1L << 42));
            keyed[i] = (q << 20) | i;
        }
        java.util.Arrays.sort(keyed);
        Object[] copy = list.toArray();
        for (int i = 0; i < size; i++) {
            @SuppressWarnings("unchecked")
            T t = (T) copy[(int) (keyed[i] & 0xFFFFF)];
            list.set(i, t);
        }
        return true;
    }

    /** Distance, stretched for chunks behind the player (up to (1 + weight) times further). Nearby chunks are unweighted. */
    private static double score(PlayerChunkMapEntry e, double[] px, double[] pz, double[] dx, double[] dz, double weight) {
        ChunkPos c = e.getPos();
        double cx = (c.x << 4) + 8, cz = (c.z << 4) + 8;
        double best = Double.MAX_VALUE;
        for (int i = 0; i < px.length; i++) {
            double ox = cx - px[i], oz = cz - pz[i];
            double dist = Math.sqrt(ox * ox + oz * oz);
            double s = dist;
            if (dist > 40) {
                double cos = (ox * dx[i] + oz * dz[i]) / dist;
                s = dist * (1 + weight * (1 - cos) * 0.5);
            }
            if (s < best) {
                best = s;
            }
        }
        return best;
    }

    private ChunkPriority() {
    }
}
