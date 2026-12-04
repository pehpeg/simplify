package com.simplify.mixin.particle;

import com.llamalad7.mixinextras.injector.WrapWithCondition;
import com.simplify.client.particle.GpuParticles;
import com.simplify.client.particle.ParticleCuller;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleManager;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayDeque;

/**
 * Relictium wraps the same Particle.renderParticle call with @WrapWithCondition for frustum culling.
 * MixinExtras chains multiple WrapWithConditions on one call, so both checks apply and neither replaces the other.
 */
@Mixin(ParticleManager.class)
public abstract class MixinParticleManager {

    @Shadow
    @Final
    private ArrayDeque<Particle>[][] fxLayers;

    // ----------------------------------------------------------- spawn limiting

    @Inject(method = "addEffect", at = @At("HEAD"), cancellable = true)
    private void simplify$limitSpawn(Particle effect, CallbackInfo ci) {
        if (!ParticleCuller.allowSpawn(effect)) {
            ci.cancel();
        }
    }

    @Inject(method = "updateEffects", at = @At("TAIL"))
    private void simplify$recount(CallbackInfo ci) {
        ParticleCuller.rebuild(this.fxLayers);
    }

    // ----------------------------------------------------------- render-time culling / density LOD

    @WrapWithCondition(
            method = {"renderParticles", "renderLitParticles"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/particle/Particle;renderParticle(Lnet/minecraft/client/renderer/BufferBuilder;Lnet/minecraft/entity/Entity;FFFFFF)V")
    )
    private boolean simplify$filterParticle(Particle particle, BufferBuilder buffer, Entity entity, float partialTicks,
                                           float rotX, float rotXZ, float rotZ, float rotYZ, float rotXY) {
        return ParticleCuller.shouldRender(particle);
    }

    // ----------------------------------------------------------- GPU batching (only active when enabled + GL4.3)

    @Inject(method = "renderParticles",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/BufferBuilder;begin(ILnet/minecraft/client/renderer/vertex/VertexFormat;)V", shift = At.Shift.AFTER),
            require = 0)
    private void simplify$beginGpuBatch(Entity entityIn, float partialTicks, CallbackInfo ci) {
        GpuParticles.beginBatch(Tessellator.getInstance().getBuffer());
    }

    @Inject(method = "renderParticles",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/Tessellator;draw()V", shift = At.Shift.AFTER),
            require = 0)
    private void simplify$flushGpuBatch(Entity entityIn, float partialTicks, CallbackInfo ci) {
        GpuParticles.endBatch();
    }

    @Inject(method = "renderParticles", at = @At("RETURN"))
    private void simplify$finishGpu(Entity entityIn, float partialTicks, CallbackInfo ci) {
        GpuParticles.endBatch();
    }
}
