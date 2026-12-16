package com.simplify.mixin.misc;

import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.ViewFrustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The game's grid of chunk sections, for terrain culling without Relictium. */
@Mixin(RenderGlobal.class)
public interface RenderGlobalFrustumAccessor {
    @Accessor("viewFrustum")
    ViewFrustum simplify$viewFrustum();
}
