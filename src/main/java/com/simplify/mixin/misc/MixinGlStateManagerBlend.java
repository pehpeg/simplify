package com.simplify.mixin.misc;

import net.minecraft.client.renderer.GlStateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * glBlendFunc sets the alpha factors too, but GlStateManager.blendFunc only records the colour ones, so its
 * record of the alpha factors goes stale (the GL state cache caught it: recorded ONE/ZERO, driver says
 * SRC_ALPHA/ONE_MINUS_SRC_ALPHA). Record them when the call really reaches the driver.
 */
@Mixin(GlStateManager.class)
public abstract class MixinGlStateManagerBlend {
    @Inject(method = "blendFunc(II)V", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glBlendFunc(II)V", remap = false), require = 0)
    private static void simplify$alphaToo(int src, int dst, CallbackInfo ci) {
        GlStateManager.blendState.srcFactorAlpha = src;
        GlStateManager.blendState.dstFactorAlpha = dst;
    }
}
