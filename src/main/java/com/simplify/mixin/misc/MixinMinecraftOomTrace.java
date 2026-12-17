package com.simplify.mixin.misc;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Diagnostic: Minecraft catches an OutOfMemoryError thrown during a frame, unloads the world and shows the
 * out-of-memory screen - without ever logging the error. This logs it (message and stack) before passing it on.
 */
@Mixin(Minecraft.class)
public abstract class MixinMinecraftOomTrace {

    @WrapOperation(method = "run", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;runGameLoop()V"), require = 0)
    private void simplify$logOom(Minecraft self, Operation<Void> original) {
        try {
            original.call(self);
        } catch (OutOfMemoryError e) {
            Runtime rt = Runtime.getRuntime();
            com.simplify.Simplify.LOG.error("[Simplify] OutOfMemoryError during a frame (Minecraft hides these): {} | heap used {} MB of {} MB",
                    e.getMessage(), (rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20, e);
            throw e;
        }
    }
}
