package com.simplify.mixin.entity;

import com.simplify.SimplifyConfig;
import com.simplify.client.cull.EntityCuller;
import com.simplify.client.cull.LodHolder;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Render.class)
public abstract class MixinRender {

    /** At entities.skipShadowsAtLod (default LOD1): drop the blob shadow (it samples up to 9 blocks and draws a quad per block). */
    @Inject(method = "renderShadow", at = @At("HEAD"), cancellable = true)
    private void simplify$skipShadow(Entity entityIn, double x, double y, double z, float shadowAlpha, float partialTicks,
                                    CallbackInfo ci) {
        if (EntityCuller.skipAt(((LodHolder) entityIn).simplify$getLod(), SimplifyConfig.ENTITIES.skipShadowsAtLod)) {
            ci.cancel();
        }
    }

    /** At entities.skipNameTagsAtLod (default LOD2): drop name tags (each one is a separate font draw with depth toggling). */
    @Inject(method = "renderLivingLabel", at = @At("HEAD"), cancellable = true)
    private void simplify$skipLabel(Entity entityIn, String str, double x, double y, double z, int maxDistance,
                                   CallbackInfo ci) {
        if (EntityCuller.skipAt(((LodHolder) entityIn).simplify$getLod(), SimplifyConfig.ENTITIES.skipNameTagsAtLod)) {
            ci.cancel();
        }
    }
}
