package com.simplify.mixin.misc;

import com.simplify.client.cull.FogTracker;
import net.minecraft.client.renderer.GlStateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Remembers the fog settings for fog culling (see FogTracker). */
@Mixin(GlStateManager.class)
public abstract class MixinGlStateManagerFog {
    @Inject(method = "setFog(I)V", at = @At("HEAD"), require = 0)
    private static void simplify$mode(int mode, CallbackInfo ci) {
        FogTracker.mode = mode;
    }

    @Inject(method = "setFogDensity", at = @At("HEAD"), require = 0)
    private static void simplify$density(float d, CallbackInfo ci) {
        FogTracker.density = d;
    }

    @Inject(method = "setFogStart", at = @At("HEAD"), require = 0)
    private static void simplify$start(float d, CallbackInfo ci) {
        FogTracker.start = d;
    }

    @Inject(method = "setFogEnd", at = @At("HEAD"), require = 0)
    private static void simplify$end(float d, CallbackInfo ci) {
        FogTracker.end = d;
    }
}
