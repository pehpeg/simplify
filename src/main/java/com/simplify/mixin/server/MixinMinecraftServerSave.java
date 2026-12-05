package com.simplify.mixin.server;

import com.simplify.server.ServerLag;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Times autosaves (shown in the F3 server breakdown). */
@Mixin(MinecraftServer.class)
public abstract class MixinMinecraftServerSave {
    @Unique
    private long simplify$saveStart;

    @Inject(method = "saveAllWorlds", at = @At("HEAD"), require = 0)
    private void simplify$saveStart(boolean silent, CallbackInfo ci) {
        simplify$saveStart = System.nanoTime();
    }

    @Inject(method = "saveAllWorlds", at = @At("RETURN"), require = 0)
    private void simplify$saveEnd(boolean silent, CallbackInfo ci) {
        ServerLag.INSTANCE.saved(System.nanoTime() - simplify$saveStart);
    }
}
