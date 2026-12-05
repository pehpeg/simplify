package com.simplify.mixin.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simplify.server.ServerLag;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ITickable;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Built-in server only: times every entity and block entity update (for the F3 lag breakdown), and lets distant
 * idle mobs skip ticks (see ServerLag#skipTick).
 */
@Mixin(World.class)
public abstract class MixinWorldTicking {

    @WrapOperation(method = "updateEntities",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/World;updateEntity(Lnet/minecraft/entity/Entity;)V"),
            require = 0)
    private void simplify$entityTick(World self, Entity e, Operation<Void> original) {
        if (!ServerLag.isIntegrated(self) || e instanceof EntityPlayer) {
            original.call(self, e);
            return;
        }
        if (ServerLag.INSTANCE.skipTick(self, e)) {
            return;
        }
        long t = System.nanoTime();
        original.call(self, e);
        ServerLag.INSTANCE.entityTicked(e, System.nanoTime() - t);
    }

    @WrapOperation(method = "updateEntities",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/ITickable;update()V"),
            require = 0)
    private void simplify$tileTick(ITickable te, Operation<Void> original) {
        World self = (World) (Object) this;
        if (!ServerLag.isIntegrated(self)) {
            original.call(te);
            return;
        }
        if (te instanceof net.minecraft.tileentity.TileEntity && ServerLag.INSTANCE.skipTileTick(self, (net.minecraft.tileentity.TileEntity) te)) {
            return;
        }
        long t = System.nanoTime();
        original.call(te);
        ServerLag.INSTANCE.tileTicked(System.nanoTime() - t);
    }
}
