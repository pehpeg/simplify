package com.simplify.mixin.server;

import net.minecraft.entity.item.EntityItem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntityItem.class)
public interface EntityItemAccessor {
    @Accessor("age")
    int simplify$getAge();

    @Accessor("age")
    void simplify$setAge(int age);
}
