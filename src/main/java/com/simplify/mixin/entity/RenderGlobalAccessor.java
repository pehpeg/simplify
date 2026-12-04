package com.simplify.mixin.entity;

import net.minecraft.client.renderer.RenderGlobal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** So the vanilla "Entities: x/y" F3 counter can be corrected when the fallback hook culls after it was counted. */
@Mixin(RenderGlobal.class)
public interface RenderGlobalAccessor {
    @Accessor("countEntitiesRendered")
    int simplify$getCountEntitiesRendered();

    @Accessor("countEntitiesRendered")
    void simplify$setCountEntitiesRendered(int value);
}
