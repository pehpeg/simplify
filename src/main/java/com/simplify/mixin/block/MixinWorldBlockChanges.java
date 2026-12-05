package com.simplify.mixin.block;

import com.simplify.client.cull.OcclusionCuller;
import com.simplify.client.cull.OpacityCache;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tells the culling opacity cache when blocks change on the client (placed, broken, chunk (re)loaded). */
@Mixin(World.class)
public abstract class MixinWorldBlockChanges {

    @Shadow
    @Final
    public boolean isRemote;

    @Inject(method = "notifyBlockUpdate", at = @At("HEAD"))
    private void simplify$blockChanged(BlockPos pos, IBlockState oldState, IBlockState newState, int flags, CallbackInfo ci) {
        if (isRemote && oldState != newState && OpacityCache.occludes(oldState) != OpacityCache.occludes(newState)) {
            // only blocks that start or stop blocking sight matter (crops growing, furnaces lighting... don't)
            OpacityCache.invalidateBlock(pos.getX(), pos.getY(), pos.getZ());
            OcclusionCuller.INSTANCE.worldChanged(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 1.0);
        }
    }

    @Inject(method = "markBlockRangeForRenderUpdate(IIIIII)V", at = @At("HEAD"))
    private void simplify$rangeChanged(int x0, int y0, int z0, int x1, int y1, int z1, CallbackInfo ci) {
        if (isRemote) {
            OpacityCache.invalidateRange(x0, y0, z0, x1, y1, z1);
            double hx = (x1 - x0 + 1) * 0.5, hy = (y1 - y0 + 1) * 0.5, hz = (z1 - z0 + 1) * 0.5;
            OcclusionCuller.INSTANCE.worldChanged(x0 + hx, y0 + hy, z0 + hz, Math.sqrt(hx * hx + hy * hy + hz * hz));
        }
    }
}
