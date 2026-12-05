package com.simplify.mixin.server;

import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ChunkProviderServer.class)
public interface ChunkProviderServerInvoker {
    @Invoker("saveChunkData")
    void simplify$saveChunkData(Chunk chunk);

    @Invoker("saveChunkExtraData")
    void simplify$saveChunkExtraData(Chunk chunk);
}
