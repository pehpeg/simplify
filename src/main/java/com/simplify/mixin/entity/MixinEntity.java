package com.simplify.mixin.entity;

import com.simplify.client.cull.Cullable;
import com.simplify.client.cull.EntityCuller;
import com.simplify.client.Stats;
import com.simplify.client.cull.LodHolder;
import com.simplify.client.lod.ImpostorManager;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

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
    @Unique
    private Object simplify$impostorKey;

    /**
     * Forge's shouldRenderInPass is the very first per-entity check in both vanilla's and Relictium's entity loops.
     * Culling here skips everything after it (other mods' visibility checks, the "rendered" counter, outline and
     * multipass bookkeeping), so culled entities cost almost nothing and F3's vanilla entity count drops too.
     */
    @Inject(method = "shouldRenderInPass", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private void simplify$earlyCull(int pass, CallbackInfoReturnable<Boolean> cir) {
        Stats.hookRenderPass++;
        if (cir.getReturnValueZ() && !EntityCuller.isWorldPassDone()
                && EntityCuller.decide((Entity) (Object) this, TileEntityRendererDispatcher.staticPlayerX,
                TileEntityRendererDispatcher.staticPlayerY, TileEntityRendererDispatcher.staticPlayerZ)) {
            cir.setReturnValue(false);
        }
    }

    @Override
    public Object simplify$getImpostorKey() {
        return this.simplify$impostorKey;
    }

    @Override
    public void simplify$setImpostorKey(Object key) {
        this.simplify$impostorKey = key;
    }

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
        if (ImpostorManager.isCapturing()) {
            return 0; // impostor pictures are captured at full detail
        }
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
