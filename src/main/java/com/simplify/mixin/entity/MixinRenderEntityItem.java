package com.simplify.mixin.entity;

import com.simplify.SimplifyConfig;
import com.simplify.client.cull.EntityCuller;
import com.simplify.client.cull.LodHolder;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.entity.RenderEntityItem;
import net.minecraft.entity.item.EntityItem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RenderEntityItem.class)
public abstract class MixinRenderEntityItem {

    /** At entities.singleItemModelAtLod (default LOD1): a stack of 64 normally draws its model 5 times; far away one copy looks identical. */
    @Inject(method = "transformModelCount", at = @At("RETURN"), cancellable = true)
    private void simplify$singleModel(EntityItem itemIn, double x, double y, double z, float partialTicks, IBakedModel model,
                                     CallbackInfoReturnable<Integer> cir) {
        if (cir.getReturnValueI() > 1 && EntityCuller.skipAt(((LodHolder) itemIn).simplify$getLod(), SimplifyConfig.ENTITIES.singleItemModelAtLod)) {
            cir.setReturnValue(1);
        }
    }
}
