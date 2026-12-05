package com.simplify.mixin.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simplify.SimplifyConfig;
import com.simplify.client.chunk.ChunkPriority;
import com.google.common.base.Predicate;
import com.simplify.server.ServerLag;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.management.PlayerChunkMap;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.world.WorldServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

import java.util.Comparator;
import java.util.List;

/**
 * Singleplayer chunk loading. Every tick the built-in server generates missing chunks within a time budget
 * (vanilla: 50 ms, at most 49 chunks) in order of plain distance. When terrain generation is expensive and you
 * move fast, it falls behind and nothing new appears ahead of you.
 * <ul>
 *   <li>Both queues (chunks to generate, chunks to send) are ordered so chunks in your movement/view direction
 *   come first.</li>
 *   <li>The time and count budget per tick are configurable.</li>
 * </ul>
 * Only active on the integrated (singleplayer / LAN host) server. All hooks are optional.
 */
@Mixin(PlayerChunkMap.class)
public abstract class MixinPlayerChunkMap {

    @Shadow
    public abstract WorldServer getWorldServer();

    /** Chunks we found missing on disk (not generated yet), so we don't try to load them every tick. */
    @org.spongepowered.asm.mixin.Unique
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet simplify$missing = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

    /** First sort in tick(): chunks still to generate/load. */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Ljava/util/Collections;sort(Ljava/util/List;Ljava/util/Comparator;)V", ordinal = 0),
            require = 0)
    private <T> void simplify$generateAheadFirst(List<T> list, Comparator<? super T> vanilla, Operation<Void> original) {
        ChunkPriority.trackMissingQueue(list);
        if (!ChunkPriority.sortAhead(getWorldServer(), list)) {
            original.call(list, vanilla);
        }
    }

    /** Second sort in tick(): chunks ready to send to the player. */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Ljava/util/Collections;sort(Ljava/util/List;Ljava/util/Comparator;)V", ordinal = 1),
            require = 0)
    private <T> void simplify$sendAheadFirst(List<T> list, Comparator<? super T> vanilla, Operation<Void> original) {
        if (!ChunkPriority.sortAhead(getWorldServer(), list)) {
            original.call(list, vanilla);
        }
    }

    /** Which missing chunks may be generated now (generation distance, adaptive budget); others only load from disk. */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/management/PlayerChunkMapEntry;hasPlayerMatching(Lcom/google/common/base/Predicate;)Z"),
            require = 0)
    private boolean simplify$mayGenerate(PlayerChunkMapEntry entry, Predicate<EntityPlayerMP> pred, Operation<Boolean> original) {
        boolean vanilla = original.call(entry, pred);
        WorldServer w = getWorldServer();
        if (!vanilla || !ChunkPriority.isActive(w)) {
            return vanilla;
        }
        return ServerLag.INSTANCE.mayGenerate(entry.getPos().x, entry.getPos().z, w.playerEntities);
    }

    /** Time chunk generation (charged to the budget); chunks we didn't allow to generate are only retried now and then. */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/management/PlayerChunkMapEntry;providePlayerChunk(Z)Z"),
            require = 0)
    private boolean simplify$provide(PlayerChunkMapEntry entry, boolean canGenerate, Operation<Boolean> original) {
        WorldServer w = getWorldServer();
        if (!ChunkPriority.isActive(w)) {
            return original.call(entry, canGenerate);
        }
        long key = ((long) entry.getPos().x << 32) ^ (entry.getPos().z & 0xFFFFFFFFL);
        if (!canGenerate) {
            // Not ours to generate yet: only a disk load. A chunk found missing on disk is only looked for again
            // every 200 ticks (it can't appear on disk unless we generate it, which clears the mark).
            if (simplify$missing.contains(key)) {
                long h = entry.getPos().x * 31L + entry.getPos().z;
                if (((w.getTotalWorldTime() + h) % 200) != 0) {
                    return false;
                }
            }
            // (Forge loads existing chunks in the background, so "no chunk yet" doesn't mean missing: ask the region file.)
            if (!w.isChunkGeneratedAt(entry.getPos().x, entry.getPos().z)) {
                if (simplify$missing.size() < 200_000) {
                    simplify$missing.add(key);
                }
                return false;
            }
            simplify$missing.remove(key);
            return original.call(entry, false);
        }
        simplify$missing.remove(key);
        long t = System.nanoTime();
        boolean r = original.call(entry, true);
        ServerLag.INSTANCE.generated(System.nanoTime() - t);
        return r;
    }

    @ModifyConstant(method = "tick", constant = @Constant(longValue = 50000000L), require = 0)
    private long simplify$genBudget(long vanilla) {
        return ChunkPriority.isActive(getWorldServer())
                ? (long) (SimplifyConfig.CHUNKS.generationBudgetMs * 1_000_000L) : vanilla;
    }

    @ModifyConstant(method = "tick", constant = @Constant(intValue = 49), require = 0)
    private int simplify$genCount(int vanilla) {
        return ChunkPriority.isActive(getWorldServer()) ? SimplifyConfig.CHUNKS.maxChunksPerTick : vanilla;
    }
}
