package com.simplify.mixin.server;

import net.minecraft.world.WorldServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(WorldServer.class)
public interface WorldServerInvoker {
    @Invoker("saveLevel")
    void simplify$saveLevel() throws net.minecraft.world.MinecraftException;
}
