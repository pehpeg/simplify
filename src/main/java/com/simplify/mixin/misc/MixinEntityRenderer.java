package com.simplify.mixin.misc;

import com.simplify.client.debug.DebugRenderer;
import net.minecraft.client.renderer.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Wraps the whole world pass in wireframe mode when the debug key is on. GUI and HUD are never affected. */
@Mixin(EntityRenderer.class)
public abstract class MixinEntityRenderer {

    @Inject(method = "renderWorldPass", at = @At("HEAD"))
    private void simplify$wireframeOn(int pass, float partialTicks, long finishTimeNano, CallbackInfo ci) {
        DebugRenderer.beginWireframe();
    }

    @Inject(method = "setupFog", at = @At("RETURN"), require = 0)
    private void simplify$fogSet(int startCoords, float partialTicks, CallbackInfo ci) {
        if (startCoords == 0) { // the terrain's fog
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
            com.simplify.client.cull.FogTracker.terrainFogSet(mc.gameSettings.renderDistanceChunks * 16f);
        }
    }

    @Inject(method = "renderWorldPass", at = @At("RETURN"))
    private void simplify$wireframeOff(int pass, float partialTicks, long finishTimeNano, CallbackInfo ci) {
        DebugRenderer.endWireframe();
    }
}
