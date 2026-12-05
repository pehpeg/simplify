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

    /** First sort in tick(): chunks still to generate/load. */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Ljava/util/Collections;sort(Ljava/util/List;Ljava/util/Comparator;)V", ordinal = 0),
            require = 0)
    private <T> void simplify$generateAheadFirst(List<T> list, Comparator<? super T> vanilla, Operation<Void> original) {
        ChunkPriority.trackMissingQueue(list);
        original.call(list, ChunkPriority.comparatorFor(getWorldServer(), list, vanilla));
    }

    /** Second sort in tick(): chunks ready to send to the player. */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Ljava/util/Collections;sort(Ljava/util/List;Ljava/util/Comparator;)V", ordinal = 1),
            require = 0)
    private <T> void simplify$sendAheadFirst(List<T> list, Comparator<? super T> vanilla, Operation<Void> original) {
        original.call(list, ChunkPriority.comparatorFor(getWorldServer(), list, vanilla));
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
        if (!canGenerate) {
            // Not ours to generate yet: only a disk load. Spread these retries out (every 10 ticks per chunk).
            long h = entry.getPos().x * 31L + entry.getPos().z;
            if (((w.getTotalWorldTime() + h) % 10) != 0) {
                return false;
            }
            return original.call(entry, false);
        }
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
