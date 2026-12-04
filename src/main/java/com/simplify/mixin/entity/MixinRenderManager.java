package com.simplify.mixin.entity;

import com.simplify.client.Stats;
import com.simplify.client.cull.EntityCuller;
import com.simplify.client.cull.LodHolder;
import com.simplify.client.lod.ImpostorManager;
import net.minecraft.client.Minecraft;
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
 * Entity hooks, earliest first (the first is in MixinEntity):
 * <ol>
 *   <li>Entity.shouldRenderInPass: the first check in every entity loop; culling there costs almost nothing.</li>
 *   <li>RenderManager.shouldRender: the visibility query.</li>
 *   <li>RenderManager.renderEntityStatic: the actual draw call. Safety net for modpacks where another mod takes over
 *   the earlier calls, and the place where LOD3 impostors replace the real model.</li>
 * </ol>
 * The decision is cached per entity per frame, so whichever hook fires first decides and the others reuse it.
 * All hook counts are shown on F3.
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
            // The entity loop already counted this one as rendered before calling us; take it back so the
            // vanilla "Entities: x/y" line on F3 reflects what was actually drawn.
            RenderGlobalAccessor rg = (RenderGlobalAccessor) Minecraft.getMinecraft().renderGlobal;
            rg.simplify$setCountEntitiesRendered(Math.max(0, rg.simplify$getCountEntitiesRendered() - 1));
            return;
        }
        if (((LodHolder) entityIn).simplify$getLod() == 3 && ImpostorManager.tryDraw(entityIn, partialTicks)) {
            ci.cancel();
        }
    }
}
