package com.pixelonmetal.mixin;

import com.pixelonmetal.diag.PomHot;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * p95 残差：ParticleEngine.render 整段计时（prtR）。
 * require=0——粒子引擎是 mod 热改面，目标缺席时静默丢计时不崩。
 */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineMixin {

    private long pom$p0;

    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void pom$pHead(PoseStack ps, MultiBufferSource.BufferSource buf,
                           LightTexture lt, Camera cam, float pt,
                           CallbackInfo ci) {
        pom$p0 = PomHot.t();
    }

    @Inject(method = "render", at = @At("TAIL"), require = 0)
    private void pom$pTail(PoseStack ps, MultiBufferSource.BufferSource buf,
                           LightTexture lt, Camera cam, float pt,
                           CallbackInfo ci) {
        PomHot.te("prtR", pom$p0);
    }
}
