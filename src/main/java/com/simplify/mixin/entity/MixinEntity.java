package com.simplify.mixin.entity;

import com.simplify.client.cull.Cullable;
import com.simplify.client.cull.EntityCuller;
import com.simplify.client.cull.LodHolder;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(Entity.class)
public abstract class MixinEntity implements Cullable, LodHolder {
    @Unique
    private volatile boolean simplify$occluded;
    @Unique
    private volatile long simplify$occlusionTime;
    @Unique
    private int simplify$lod;
    @Unique
    private long simplify$lodFrame = -1;
    @Unique
    private long simplify$cullFrame = -1;
    @Unique
    private boolean simplify$culled;

    @Override
    public void simplify$setOcclusionResult(boolean occluded, long timeNanos) {
        this.simplify$occlusionTime = timeNanos;
        this.simplify$occluded = occluded;
    }

    @Override
    public boolean simplify$isOccluded(long nowNanos) {
        return this.simplify$occluded && nowNanos - this.simplify$occlusionTime < EntityCuller.occlusionTtlNanos();
    }

    @Override
    public int simplify$getLod() {
        // Only valid during this frame's world pass; GUI renders (inventory, horse screen) always get full detail.
        return EntityCuller.isLodValid(this.simplify$lodFrame) ? this.simplify$lod : 0;
    }

    @Override
    public long simplify$getCullFrame() {
        return this.simplify$cullFrame;
    }

    @Override
    public boolean simplify$wasCulled() {
        return this.simplify$culled;
    }

    @Override
    public void simplify$setCullResult(long frame, boolean culled) {
        this.simplify$cullFrame = frame;
        this.simplify$culled = culled;
    }

    @Override
    public void simplify$setLod(int lod) {
        this.simplify$lod = lod;
        this.simplify$lodFrame = EntityCuller.frame();
    }
}
