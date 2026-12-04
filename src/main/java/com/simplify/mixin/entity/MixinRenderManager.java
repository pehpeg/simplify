package com.simplify.mixin.entity;

import com.simplify.client.cull.EntityCuller;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Both vanilla's and Relictium's entity loops ask RenderManager.shouldRender before drawing,
 * so hooking its result layers our checks on top of whatever culling already ran.
 */
@Mixin(RenderManager.class)
public abstract class MixinRenderManager {

    @Inject(method = "shouldRender", at = @At("RETURN"), cancellable = true)
    private void simplify$cull(Entity entityIn, ICamera camera, double camX, double camY, double camZ,
                              CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && EntityCuller.shouldCull(entityIn, camX, camY, camZ)) {
            cir.setReturnValue(false);
        }
    }
}
