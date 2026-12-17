package com.simplify.mixin.vulkanmodnext;

import com.llamalad7.mixinextras.injector.WrapWithCondition;
import com.simplify.client.particle.ParticleCuller;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * When VulkanMod-Next draws particles with Vulkan it cancels vanilla's ParticleManager.renderParticles at the head and
 * runs its own copy of the loop, so Simplify's particle culling on vanilla's loop never runs. Same filter, applied to
 * its loop. Only loaded when VulkanMod-Next is installed (the config is optional).
 */
@Pseudo
@Mixin(targets = "net.vulkanmodnext.client.ParticleHooks", remap = false)
public abstract class MixinVulkanParticleHooks {

    @WrapWithCondition(method = "render",
            at = @At(value = "INVOKE", remap = true,
                    target = "Lnet/minecraft/client/particle/Particle;renderParticle(Lnet/minecraft/client/renderer/BufferBuilder;Lnet/minecraft/entity/Entity;FFFFFF)V"),
            require = 0)
    private static boolean simplify$filterParticle(Particle particle, BufferBuilder buffer, Entity entity, float partialTicks,
                                                  float rotX, float rotXZ, float rotZ, float rotYZ, float rotXY) {
        return ParticleCuller.shouldRender(particle);
    }
}
