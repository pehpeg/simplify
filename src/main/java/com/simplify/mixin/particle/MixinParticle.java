package com.simplify.mixin.particle;

import com.simplify.client.cull.ClassFilter;
import com.simplify.client.particle.GpuParticles;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks the base billboard implementation. Subclasses that tweak scale/colour and then call
 * super.renderParticle() land here too, after their tweaks, so they are batched correctly.
 */
@Mixin(Particle.class)
public abstract class MixinParticle {
    @Shadow protected double prevPosX;
    @Shadow protected double prevPosY;
    @Shadow protected double prevPosZ;
    @Shadow protected double posX;
    @Shadow protected double posY;
    @Shadow protected double posZ;
    @Shadow protected int particleTextureIndexX;
    @Shadow protected int particleTextureIndexY;
    @Shadow protected float particleScale;
    @Shadow protected float particleRed;
    @Shadow protected float particleGreen;
    @Shadow protected float particleBlue;
    @Shadow protected float particleAlpha;
    @Shadow protected TextureAtlasSprite particleTexture;
    @Shadow protected float particleAngle;
    @Shadow protected float prevParticleAngle;

    @Shadow
    public abstract int getBrightnessForRender(float partialTick);

    @Inject(method = "renderParticle", at = @At("HEAD"), cancellable = true)
    private void simplify$gpuCapture(BufferBuilder buffer, Entity entityIn, float partialTicks,
                                    float rotationX, float rotationZ, float rotationYZ, float rotationXY, float rotationXZ,
                                    CallbackInfo ci) {
        if (!GpuParticles.isCapturing(buffer) || ClassFilter.isParticleExempt(this.getClass())) {
            return;
        }

        // Same math as vanilla Particle.renderParticle, minus the per-vertex work.
        float u0 = this.particleTextureIndexX / 16.0F;
        float u1 = u0 + 0.0624375F;
        float v0 = this.particleTextureIndexY / 16.0F;
        float v1 = v0 + 0.0624375F;
        if (this.particleTexture != null) {
            u0 = this.particleTexture.getMinU();
            u1 = this.particleTexture.getMaxU();
            v0 = this.particleTexture.getMinV();
            v1 = this.particleTexture.getMaxV();
        }
        float x = (float) (this.prevPosX + (this.posX - this.prevPosX) * partialTicks - Particle.interpPosX);
        float y = (float) (this.prevPosY + (this.posY - this.prevPosY) * partialTicks - Particle.interpPosY);
        float z = (float) (this.prevPosZ + (this.posZ - this.prevPosZ) * partialTicks - Particle.interpPosZ);
        float angle = 0.0F;
        if (this.particleAngle != 0.0F) {
            // (sic) vanilla extrapolates rather than interpolates here; matched exactly.
            angle = this.particleAngle + (this.particleAngle - this.prevParticleAngle) * partialTicks;
        }

        GpuParticles.add(rotationX, rotationZ, rotationYZ, rotationXY, rotationXZ,
                x, y, z, 0.1F * this.particleScale,
                u0, u1, v0, v1,
                this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha,
                this.getBrightnessForRender(partialTicks), angle);
        ci.cancel();
    }
}
