package com.simplify.mixin.entity;

import net.minecraft.client.renderer.entity.Render;
import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Lets impostors tell mob variants apart (e.g. villager professions, horse coats) by their texture. */
@Mixin(Render.class)
public interface RenderInvoker {
    @Invoker("getEntityTexture")
    ResourceLocation simplify$getEntityTexture(Entity entity);
}
