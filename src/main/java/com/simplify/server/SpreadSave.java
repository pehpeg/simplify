package com.simplify.server;

import com.simplify.Simplify;
import com.simplify.mixin.server.ChunkProviderServerInvoker;
import com.simplify.mixin.server.WorldServerInvoker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Autosave without the freeze: vanilla saves every loaded chunk in one tick every 45 s (over a second with
 * thousands of chunks loaded). Here the world/level data and mods' save hooks run at the same moment as vanilla,
 * but the chunks are written a few milliseconds' worth per tick until all are done. Saving on quit is untouched.
 */
public final class SpreadSave {
    private static final ArrayDeque<Object[]> QUEUE = new ArrayDeque<>(); // {WorldServer, Chunk}
    private static long savedNs;
    private static int savedChunks;

    /** Replaces the periodic saveAllWorlds(true) (server thread). */
    public static void start(MinecraftServer server) {
        if (!QUEUE.isEmpty()) {
            flush(Long.MAX_VALUE); // previous round not finished yet: finish it first
        }
        long t = System.nanoTime();
        for (WorldServer w : server.worlds) {
            if (w == null) {
                continue;
            }
            ChunkProviderServer cp = w.getChunkProvider();
            if (!cp.canSave()) {
                continue;
            }
            try {
                ((WorldServerInvoker) w).simplify$saveLevel();
            } catch (Exception e) {
                Simplify.LOG.warn("Saving level data failed", e);
            }
            MinecraftForge.EVENT_BUS.post(new WorldEvent.Save(w));
            List<Chunk> loaded = new ArrayList<>(cp.getLoadedChunks());
            for (Chunk c : loaded) {
                if (c != null) {
                    QUEUE.add(new Object[]{w, c});
                }
            }
            // as vanilla: chunks nobody is watching any more get unloaded
            for (Chunk c : loaded) {
                if (c != null && !w.getPlayerChunkMap().contains(c.x, c.z)) {
                    cp.queueUnload(c);
                }
            }
        }
        savedNs = System.nanoTime() - t;
        savedChunks = 0;
    }

    /** Each server tick: write queued chunks for up to budgetNs. */
    public static void tick(long budgetNs) {
        if (!QUEUE.isEmpty()) {
            flush(budgetNs);
        }
    }

    private static void flush(long budgetNs) {
        long t0 = System.nanoTime();
        while (!QUEUE.isEmpty()) {
            Object[] e = QUEUE.poll();
            WorldServer w = (WorldServer) e[0];
            Chunk c = (Chunk) e[1];
            ChunkProviderServer cp = w.getChunkProvider();
            // skip chunks unloaded since (they were saved when unloading) or not changed
            if (cp.getLoadedChunk(c.x, c.z) == c && c.needsSaving(true)) {
                try {
                    ((ChunkProviderServerInvoker) cp).simplify$saveChunkData(c);
                    ((ChunkProviderServerInvoker) cp).simplify$saveChunkExtraData(c);
                    c.setModified(false);
                    savedChunks++;
                } catch (Throwable ex) {
                    Simplify.LOG.warn("Saving chunk {},{} failed", c.x, c.z, ex);
                }
            }
            if (System.nanoTime() - t0 > budgetNs) {
                break;
            }
        }
        savedNs += System.nanoTime() - t0;
    }

    public static boolean busy() {
        return !QUEUE.isEmpty();
    }

    public static int queued() {
        return QUEUE.size();
    }

    public static void clear() {
        QUEUE.clear();
    }

    private SpreadSave() {
    }
}
