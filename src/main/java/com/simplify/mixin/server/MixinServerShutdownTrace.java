package com.simplify.mixin.server;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Diagnostic: logs who asked the server to stop, with the full call stack. Found because the in-game test's world
 * closed by itself in a large modpack with nothing in the log saying why.
 */
@Mixin(MinecraftServer.class)
public abstract class MixinServerShutdownTrace {

    @Inject(method = "initiateShutdown", at = @At("HEAD"), require = 0)
    private void simplify$traceShutdown(CallbackInfo ci) {
        com.simplify.Simplify.LOG.warn("[Simplify] server shutdown requested from thread '{}'", Thread.currentThread().getName(),
                new Throwable("who asked the server to stop"));
    }
}
