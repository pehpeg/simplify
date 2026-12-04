package com.simplify.mixin.entity;

import com.simplify.client.Stats;
import com.simplify.client.cull.EntityCuller;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Two hooks, because large modpacks can take over either call:
 * <ul>
 *   <li>shouldRender: the visibility query vanilla's and Relictium's entity loops make first;</li>
 *   <li>renderEntityStatic: the call that actually draws each entity in the world. This one is the safety net:
 *   if another mod intercepts shouldRender, culling and LOD still apply here.</li>
 * </ul>
 * The decision is cached per entity per frame, so whichever hook fires first decides and the other reuses it.
 * Both hook counts are shown on F3 so it's obvious which path a modpack uses.
 */
@Mixin(RenderManager.class)
public abstract class MixinRenderManager {

    @Inject(method = "shouldRender", at = @At("RETURN"), cancellable = true)
    private void simplify$cull(Entity entityIn, ICamera camera, double camX, double camY, double camZ,
                               CallbackInfoReturnable<Boolean> cir) {
        Stats.hookShouldRender++;
        if (cir.getReturnValueZ() && !EntityCuller.isWorldPassDone()
                && EntityCuller.decide(entityIn, camX, camY, camZ)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "renderEntityStatic", at = @At("HEAD"), cancellable = true)
    private void simplify$cullAtDraw(Entity entityIn, float partialTicks, boolean hideDebugBox, CallbackInfo ci) {
        Stats.hookRenderStatic++;
        if (EntityCuller.isWorldPassDone()) {
            return; // only cull inside the world pass
        }
        if (EntityCuller.decide(entityIn, TileEntityRendererDispatcher.staticPlayerX,
                TileEntityRendererDispatcher.staticPlayerY, TileEntityRendererDispatcher.staticPlayerZ)) {
            ci.cancel();
        }
    }
}
