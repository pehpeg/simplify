package com.simplify.mixin.misc;

import com.simplify.SimplifyConfig;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Background FPS cap: no point rendering 200 fps into a window nobody is looking at. */
@Mixin(Minecraft.class)
public abstract class MixinMinecraft {

    @Inject(method = "getLimitFramerate", at = @At("RETURN"), cancellable = true)
    private void simplify$backgroundFps(CallbackInfoReturnable<Integer> cir) {
        if (!SimplifyConfig.enabled) {
            return;
        }
        int cap = 0;
        if (!Display.isVisible() && SimplifyConfig.MISC.minimizedFps > 0) {
            cap = SimplifyConfig.MISC.minimizedFps;
        } else if (!Display.isActive() && SimplifyConfig.MISC.unfocusedFps > 0) {
            cap = SimplifyConfig.MISC.unfocusedFps;
        }
        if (cap > 0 && cap < cir.getReturnValueI()) {
            cir.setReturnValue(cap);
        }
    }
}
