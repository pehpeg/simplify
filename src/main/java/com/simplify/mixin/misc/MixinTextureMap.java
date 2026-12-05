package com.simplify.mixin.misc;

import com.simplify.client.test.AutoTest;
import net.minecraft.client.renderer.texture.TextureMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Automated test only: animated textures (lava, water, fire) stay still so screenshots taken a few frames apart compare exactly. */
@Mixin(TextureMap.class)
public abstract class MixinTextureMap {
    @Inject(method = "updateAnimations", at = @At("HEAD"), cancellable = true, require = 0)
    private void simplify$freezeForTest(CallbackInfo ci) {
        if (AutoTest.ENABLED) {
            ci.cancel();
        }
    }
}
