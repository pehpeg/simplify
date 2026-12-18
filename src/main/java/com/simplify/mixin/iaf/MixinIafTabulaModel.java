package com.simplify.mixin.iaf;

import com.simplify.client.anim.PoseCache;
import net.minecraft.client.model.ModelBase;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ice and Fire's Tabula models (dragons, sea serpents...) run their whole animator in setRotationAngles,
 * every time the creature is drawn: the model, then each layer (eyes, armour) again. The pose is reused
 * within a frame and re-worked a limited number of times a second (see PoseCache).
 */
@Pseudo
@Mixin(targets = "com.github.alexthe666.iceandfire.client.model.util.IceAndFireTabulaModel", remap = false)
public abstract class MixinIafTabulaModel {
    @Inject(method = "func_78087_a(FFFFFFLnet/minecraft/entity/Entity;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private void simplify$reusePose(float a, float b, float c, float d, float e, float f, Entity entity, CallbackInfo ci) {
        if (PoseCache.reuse((ModelBase) (Object) this, entity)) ci.cancel();
    }

    @Inject(method = "func_78087_a(FFFFFFLnet/minecraft/entity/Entity;)V", at = @At("RETURN"), require = 0)
    private void simplify$storePose(float a, float b, float c, float d, float e, float f, Entity entity, CallbackInfo ci) {
        PoseCache.store((ModelBase) (Object) this, entity);
    }
}
