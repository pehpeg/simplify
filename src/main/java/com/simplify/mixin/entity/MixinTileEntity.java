package com.simplify.mixin.entity;

import com.simplify.client.cull.Cullable;
import com.simplify.client.cull.EntityCuller;
import net.minecraft.tileentity.TileEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(TileEntity.class)
public abstract class MixinTileEntity implements Cullable {
    @Unique
    private volatile boolean simplify$occluded;
    @Unique
    private volatile long simplify$occlusionTime;

    @Override
    public void simplify$setOcclusionResult(boolean occluded, long timeNanos) {
        this.simplify$occlusionTime = timeNanos;
        this.simplify$occluded = occluded;
    }

    @Override
    public boolean simplify$isOccluded(long nowNanos) {
        return this.simplify$occluded && nowNanos - this.simplify$occlusionTime < EntityCuller.occlusionTtlNanos();
    }
}
