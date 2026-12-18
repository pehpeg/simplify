package com.simplify.mixin.hudmods;

import com.simplify.client.gl.GlStateCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.FloatBuffer;

/**
 * FirmGrip's GlGuard saves the GL state before each of its effects by asking the driver ~19 questions;
 * they are answered from the game's own record instead (see GlStateCache). Its restore skips the
 * capabilities the (checked) record already has right.
 */
@Pseudo
@Mixin(targets = "com.firmgrip.client.GlGuard", remap = false)
public abstract class MixinFirmGripGlGuard {
    @Inject(method = "push", at = @At("HEAD"), require = 0)
    private static void simplify$begin(CallbackInfo ci) {
        GlStateCache.beginPush();
    }

    @Redirect(method = "push", at = @At(value = "INVOKE", target = "Lcom/firmgrip/client/GlGuard;getInt(I)I"), require = 0)
    private static int simplify$getInt(int pname) {
        return GlStateCache.getInt(pname);
    }

    @Redirect(method = "push", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glIsEnabled(I)Z"), require = 0)
    private static boolean simplify$isEnabled(int cap) {
        return GlStateCache.isEnabled(cap);
    }

    @Redirect(method = "push", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glGetBoolean(I)Z"), require = 0)
    private static boolean simplify$getBoolean(int pname) {
        return GlStateCache.getBoolean(pname);
    }

    @Redirect(method = "push", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glGetFloat(ILjava/nio/FloatBuffer;)V"), require = 0)
    private static void simplify$getFloat(int pname, FloatBuffer buf) {
        GlStateCache.getFloat(pname, buf);
    }

    @Inject(method = "cap", at = @At("HEAD"), cancellable = true, require = 0)
    private static void simplify$cap(int cap, boolean on, CallbackInfo ci) {
        if (GlStateCache.capAlreadySet(cap, on)) ci.cancel();
    }

    @Redirect(method = "push", at = @At(value = "INVOKE", target = "Lcom/firmgrip/client/GlGuard;unit(I)V"), require = 0)
    private static void simplify$unit(int unit) {
        GlStateCache.saveUnit(unit);
    }

    @Redirect(method = "pop", at = @At(value = "INVOKE", target = "Lcom/firmgrip/client/GlGuard;unit(I)V"), require = 0)
    private static void simplify$restoreUnit(int unit) {
        GlStateCache.restoreUnit(unit);
    }

    @Inject(method = "hud", at = @At("HEAD"), cancellable = true, require = 0)
    private static void simplify$hud(CallbackInfo ci) {
        if (GlStateCache.hudFast()) ci.cancel();
    }
}
