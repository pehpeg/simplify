package com.simplify.mixin.entity;

import com.simplify.client.cull.EntityCuller;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.tileentity.TileEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The 3-argument render() is the world-render entry point for TESRs, used by both vanilla's RenderGlobal and
 * Relictium's SodiumWorldRenderer. Item rendering (TileEntityItemStackRenderer) uses a different overload,
 * so chests in your inventory are never affected.
 */
@Mixin(TileEntityRendererDispatcher.class)
public abstract class MixinTileEntityRendererDispatcher {

    @Inject(method = "render(Lnet/minecraft/tileentity/TileEntity;FI)V", at = @At("HEAD"), cancellable = true)
    private void simplify$cullTile(TileEntity te, float partialTicks, int destroyStage, CallbackInfo ci) {
        if (EntityCuller.shouldCullTile(te, TileEntityRendererDispatcher.staticPlayerX,
                TileEntityRendererDispatcher.staticPlayerY, TileEntityRendererDispatcher.staticPlayerZ, destroyStage)) {
            ci.cancel();
        }
    }
}
