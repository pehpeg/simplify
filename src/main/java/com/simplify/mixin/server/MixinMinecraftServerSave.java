package com.simplify.mixin.server;

import com.simplify.server.ServerLag;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Times saves (shown in the F3 server breakdown) and spreads the periodic autosave over several ticks. */
@Mixin(MinecraftServer.class)
public abstract class MixinMinecraftServerSave {

    /** The every-45-seconds autosave in tick(): spread it out (singleplayer only). Saving on quit is not touched. */
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;saveAllWorlds(Z)V"), require = 0)
    private void simplify$spreadAutosave(MinecraftServer self, boolean silent,
                                         com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
        if (com.simplify.SimplifyConfig.enabled && com.simplify.SimplifyConfig.SERVER.spreadAutosave && !self.isDedicatedServer()) {
            long t = System.nanoTime();
            com.simplify.server.SpreadSave.start(self);
            ServerLag.INSTANCE.saved(System.nanoTime() - t);
            return;
        }
        original.call(self, silent);
    }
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
