package com.simplify.mixin.block;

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
        if (isRemote) {
            OpacityCache.invalidateBlock(pos.getX(), pos.getY(), pos.getZ());
        }
    }

    @Inject(method = "markBlockRangeForRenderUpdate(IIIIII)V", at = @At("HEAD"))
    private void simplify$rangeChanged(int x0, int y0, int z0, int x1, int y1, int z1, CallbackInfo ci) {
        if (isRemote) {
            OpacityCache.invalidateRange(x0, y0, z0, x1, y1, z1);
        }
    }
}
