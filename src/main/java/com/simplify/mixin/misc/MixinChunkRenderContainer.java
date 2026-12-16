package com.simplify.mixin.misc;

import com.simplify.client.cull.VanillaTerrain;
import net.minecraft.client.renderer.ChunkRenderContainer;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.BlockRenderLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Cave/terrain culling with the game's own renderer (vanilla or OptiFine): leave hidden sections out of the draw list. */
@Mixin(ChunkRenderContainer.class)
public abstract class MixinChunkRenderContainer {
    @Inject(method = "addRenderChunk", at = @At("HEAD"), cancellable = true, require = 0)
    private void simplify$caveCull(RenderChunk renderChunk, BlockRenderLayer layer, CallbackInfo ci) {
        if (VanillaTerrain.skip(renderChunk)) {
            ci.cancel();
        }
    }
}
