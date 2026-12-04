package com.simplify.mixin.entity;

import com.simplify.SimplifyConfig;
import com.simplify.client.cull.EntityCuller;
import com.simplify.client.cull.LodHolder;
import net.minecraft.client.renderer.entity.RenderLivingBase;
import net.minecraft.entity.EntityLivingBase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderLivingBase.class)
public abstract class MixinRenderLivingBase {

    /**
     * At entities.skipLayersAtLod (default LOD2): skip render layers (armor, held items, capes, elytra, sheep wool, spider eyes, modded layers...).
     * Armor alone re-renders the whole model up to 4 more times, so this is the big win for distant mobs.
     */
    @Inject(method = "renderLayers", at = @At("HEAD"), cancellable = true)
    private void simplify$skipLayers(EntityLivingBase entity, float limbSwing, float limbSwingAmount, float partialTicks,
                                    float ageInTicks, float netHeadYaw, float headPitch, float scale, CallbackInfo ci) {
        if (EntityCuller.skipAt(((LodHolder) entity).simplify$getLod(), SimplifyConfig.ENTITIES.skipLayersAtLod)) {
            ci.cancel();
        }
    }
}
