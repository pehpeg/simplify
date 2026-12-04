package com.simplify.mixin.relictium;

import com.simplify.client.Stats;
import com.simplify.client.cull.TerrainCuller;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderContainer;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderManager;
import me.jellysquid.mods.sodium.client.render.chunk.data.ChunkRenderBounds;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Cave/terrain culling. addChunkToRenderLists only decides whether an already-visible section is drawn;
 * Relictium's graph traversal, rebuild scheduling and block-entity collection happen elsewhere and are untouched.
 */
@Mixin(value = ChunkRenderManager.class, remap = false)
public abstract class MixinChunkRenderManager {

    @Shadow
    public abstract void markDirty();

    @Inject(method = "addChunkToRenderLists", at = @At("HEAD"), cancellable = true, require = 0)
    private void simplify$caveCull(ChunkRenderContainer<?> render, CallbackInfo ci) {
        Stats.hookTerrain++;
        TerrainCuller.setDirtyHook(this::markDirty);
        ChunkRenderBounds b = render.getBounds();
        if (TerrainCuller.shouldSkip(render.getOriginX(), render.getOriginY(), render.getOriginZ(),
                b.x1, b.y1, b.z1, b.x2, b.y2, b.z2)) {
            ci.cancel();
        }
    }
}
