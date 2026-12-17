package com.simplify.mixin.misc;

import com.simplify.client.gl.GlStateCache;
import net.minecraft.client.renderer.OpenGlHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Remembers the shader program in use, so the GL state cache needn't ask the driver for it. */
@Mixin(OpenGlHelper.class)
public abstract class MixinOpenGlHelperProgram {
    @Inject(method = "glUseProgram", at = @At("HEAD"), require = 0)
    private static void simplify$program(int program, CallbackInfo ci) {
        GlStateCache.program = program;
    }
}
