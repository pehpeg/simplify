package com.simplify.server;

import com.simplify.SimplifyConfig;
import com.simplify.client.cull.EntityRules;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLiving;
import net.minecraft.entity.passive.AbstractHorse;
import net.minecraft.entity.passive.EntityTameable;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Singleplayer server lag: measures where the built-in server's tick time goes (for F3), runs the adaptive world
 * generation budget, and decides which distant mobs may skip a tick. Server thread, except the volatile snapshot.
 */
public final class ServerLag {
    public static final ServerLag INSTANCE = new ServerLag();

    // ---- per-tick accumulators (server thread)
    long genNs, entNs, teNs, chunkMapNs;
    int entTicked, entSkipped, teSkipped;
    private final Map<Class<?>, long[]> perClass = new HashMap<>();
    private int ticks;
    private long sumGen, sumEnt, sumTe, sumChunkMap;
    private int sumTicked, sumSkipped, sumTeSkipped;
    private long lastSaveNs;

    // ---- adaptive generation
    private double genTokens;     // ms of generation allowed right now
    private double avgOtherMs = 0; // tick time not spent generating, smoothed
    private double lastBudgetMs;

    /** Snapshot for F3 (render thread). */
    public volatile String[] f3 = new String[0];

    // ------------------------------------------------------------------ server-side hooks

    public static boolean isIntegrated(World w) {
        return SimplifyConfig.enabled && w instanceof WorldServer && w.getMinecraftServer() != null
                && !w.getMinecraftServer().isDedicatedServer();
    }

    /** Should this entity skip its tick this time (distant, idle mob)? */
    public boolean skipTick(World w, Entity e) {
        SimplifyConfig.Server cfg = SimplifyConfig.SERVER;
        boolean item = e instanceof net.minecraft.entity.item.EntityItem || e instanceof net.minecraft.entity.item.EntityXPOrb;
        if (!cfg.throttleDistantMobs || !(e instanceof EntityLiving || item)) {
            return false;
        }
        double d2 = nearestPlayerDist2(w, e.posX, e.posZ);
        double far = cfg.fullSpeedDistance * 16.0;
        int interval = cfg.fullSpeedDistance > 0 && d2 > far * far ? Math.max(cfg.farMobTickInterval, cfg.distantMobTickInterval)
                : d2 > (double) cfg.mobActiveRange * cfg.mobActiveRange ? cfg.distantMobTickInterval : 1;
        if (interval <= 1 || ((w.getTotalWorldTime() + e.getEntityId()) % interval) == 0) {
            return false; // close enough, or its turn
        }
        if (item) {
            // dropped items / XP far away: skip, but keep their despawn clock running so they don't pile up
            if (e instanceof net.minecraft.entity.item.EntityItem) {
                com.simplify.mixin.server.EntityItemAccessor a = (com.simplify.mixin.server.EntityItemAccessor) e;
                int age = a.simplify$getAge();
                if (age != -32768) { // -32768 = never despawns
                    a.simplify$setAge(age + 1);
                }
            } else {
                ((net.minecraft.entity.item.EntityXPOrb) e).xpOrbAge++;
            }
            entSkipped++;
            return true;
        }
        EntityLiving m = (EntityLiving) e;
        if (m.isBeingRidden() || m.isRiding() || !m.isNonBoss() || m.hurtTime > 0 || m.hasCustomName()
                || m.getAttackTarget() instanceof EntityPlayer || m.getRevengeTarget() != null) {
            return false;
        }
        if ((m instanceof EntityTameable && ((EntityTameable) m).isTamed()) || (m instanceof AbstractHorse && ((AbstractHorse) m).isTame())) {
            return false;
        }
        if (EntityRules.neverThrottle(m.getClass())) {
            return false;
        }
        entSkipped++;
        return true;
    }

    /** Horizontal squared distance to the nearest player in this world (MAX_VALUE if none). */
    static double nearestPlayerDist2(World w, double x, double z) {
        double best = Double.MAX_VALUE;
        List<EntityPlayer> ps = w.playerEntities;
        for (int i = 0; i < ps.size(); i++) {
            EntityPlayer p = ps.get(i);
            double dx = p.posX - x, dz = p.posZ - z;
            best = Math.min(best, dx * dx + dz * dz);
        }
        return best;
    }

    /** Should this block entity skip its tick this time (beyond the full-speed distance)? */
    public boolean skipTileTick(World w, net.minecraft.tileentity.TileEntity te) {
        SimplifyConfig.Server cfg = SimplifyConfig.SERVER;
        if (cfg.fullSpeedDistance <= 0 || cfg.farBlockEntityTickInterval <= 1) {
            return false;
        }
        net.minecraft.util.math.BlockPos pos = te.getPos();
        if (((w.getTotalWorldTime() + pos.hashCode()) % cfg.farBlockEntityTickInterval) == 0) {
            return false;
        }
        double far = cfg.fullSpeedDistance * 16.0;
        if (nearestPlayerDist2(w, pos.getX() + 0.5, pos.getZ() + 0.5) <= far * far) {
            return false;
        }
        teSkipped++;
        return true;
    }

    public void entityTicked(Entity e, long ns) {
        entNs += ns;
        entTicked++;
        long[] a = perClass.get(e.getClass());
        if (a == null) {
            a = new long[2];
            perClass.put(e.getClass(), a);
        }
        a[0] += ns;
        a[1]++;
    }

    public void tileTicked(long ns) {
        teNs += ns;
    }

    public void chunkMapTicked(long ns) {
        chunkMapNs += ns;
    }

    public void generated(long ns) {
        genNs += ns;
        genTokens -= ns / 1e6;
    }

    public void saved(long ns) {
        lastSaveNs = ns;
    }

    /** May the chunk map generate new terrain now? (Called per chunk, server thread.) */
    public boolean mayGenerate(int chunkX, int chunkZ, List<? extends EntityPlayer> players) {
        SimplifyConfig.Server cfg = SimplifyConfig.SERVER;
        int nearest = Integer.MAX_VALUE;
        for (EntityPlayer p : players) {
            int d = Math.max(Math.abs((((int) Math.floor(p.posX)) >> 4) - chunkX), Math.abs((((int) Math.floor(p.posZ)) >> 4) - chunkZ));
            nearest = Math.min(nearest, d);
        }
        if (nearest <= cfg.alwaysGenerateRadius) {
            return true;
        }
        if (cfg.generationDistance > 0 && nearest > cfg.generationDistance) {
            return false;
        }
        return !cfg.adaptiveGeneration || genTokens > 0;
    }

    @SubscribeEvent
    public void onWorldUnload(net.minecraftforge.event.world.WorldEvent.Unload event) {
        if (event.getWorld() instanceof WorldServer) {
            SpreadSave.clear(); // whatever wasn't written yet is saved by the unload / next autosave
        }
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            SpreadSave.tick(SimplifyConfig.SERVER.autosaveMsPerTick * 1_000_000L);
        }
        if (event.phase == TickEvent.Phase.START) {
            // refill the generation budget from what the rest of the tick has been leaving free
            SimplifyConfig.Server cfg = SimplifyConfig.SERVER;
            double budget = Math.max(cfg.minGenerationMs, cfg.targetTickMs - avgOtherMs);
            lastBudgetMs = budget;
            genTokens = Math.min(genTokens + budget, budget * 2);
            return;
        }
        net.minecraft.server.MinecraftServer s = net.minecraftforge.fml.common.FMLCommonHandler.instance().getMinecraftServerInstance();
        if (s == null || s.isDedicatedServer()) {
            return;
        }
        long last = s.tickTimeArray[s.getTickCounter() % 100];
        double tickMs = last / 1e6, genMs = genNs / 1e6;
        avgOtherMs += ((tickMs - genMs) - avgOtherMs) * 0.1;
        sumGen += genNs;
        sumEnt += entNs;
        sumTe += teNs;
        sumChunkMap += chunkMapNs;
        sumTicked += entTicked;
        sumSkipped += entSkipped;
        sumTeSkipped += teSkipped;
        genNs = entNs = teNs = chunkMapNs = 0;
        entTicked = entSkipped = teSkipped = 0;
        if (++ticks >= 20) {
            snapshot(s);
        }
    }

    private void snapshot(net.minecraft.server.MinecraftServer s) {
        double n = ticks;
        long sum = 0;
        for (long t : s.tickTimeArray) {
            sum += t;
        }
        double mspt = sum / (double) s.tickTimeArray.length / 1e6;
        double gen = sumGen / n / 1e6, ent = sumEnt / n / 1e6, te = sumTe / n / 1e6, map = sumChunkMap / n / 1e6;
        double other = Math.max(0, mspt - gen - ent - te - Math.max(0, map - gen));
        List<Map.Entry<Class<?>, long[]>> top = new ArrayList<>(perClass.entrySet());
        top.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
        StringBuilder slow = new StringBuilder();
        for (int i = 0; i < Math.min(3, top.size()); i++) {
            Map.Entry<Class<?>, long[]> e = top.get(i);
            if (i > 0) {
                slow.append(", ");
            }
            slow.append(String.format("%s %.1f ms (%d)", e.getKey().getSimpleName(), e.getValue()[0] / n / 1e6,
                    Math.round(e.getValue()[1] / n)));
        }
        List<String> out = new ArrayList<>();
        out.add(String.format("Server %.1f ms/tick: world gen %.1f (budget %.0f) | entities %.1f (%d ticked, %d skipped far away) | "
                        + "block entities %.1f (%d skipped far away) | other %.1f", mspt, gen, lastBudgetMs, ent, Math.round(sumTicked / n),
                Math.round(sumSkipped / n), te, Math.round(sumTeSkipped / n), other));
        if (slow.length() > 0) {
            out.add("Slowest (per tick): " + slow + (lastSaveNs > 0 ? String.format(" | last autosave %.0f ms%s", lastSaveNs / 1e6,
                    SpreadSave.busy() ? " (spread: " + SpreadSave.queued() + " chunks left)" : "") : ""));
        }
        f3 = out.toArray(new String[0]);
        ticks = 0;
        sumGen = sumEnt = sumTe = sumChunkMap = 0;
        sumTicked = sumSkipped = sumTeSkipped = 0;
        perClass.clear();
    }

    private ServerLag() {
    }
}
