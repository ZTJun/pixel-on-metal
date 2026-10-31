package com.pixelonmetal.mixin;

import com.mojang.blaze3d.shaders.EffectProgram;
import com.mojang.blaze3d.shaders.Uniform;
import com.pixelonmetal.diag.PomState;
import com.pixelonmetal.facade.PomFacade;
import com.pixelonmetal.shader.PomPrograms;
import net.minecraft.client.renderer.EffectInstance;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * P1d：post 链程序物化——EffectInstance（decomp fjn）是 PostChain/PostPass 的
 * program 宿主（transparency/entity_outline/用户效果全靠它）。
 * ctor(ResourceManager,String) RETURN 走与 ShaderInstance 同链；
 * shaderDir="shaders/program/"（core 侧为 shaders/core/，EffectInstance 类内
 * EFFECT_SHADER_PATH 常量同值）。
 * attributeNames 可为 null（JSON 无 attributes 键时）——post quad 恒
 * POSITION-only（BufferUploader.drawWithShader 的 POSITION 格式）→ 兜底
 * ["Position"]。
 * apply() RETURN 装箱 uniform 值（与 ShaderInstanceMixin 同时机语义）；
 * close() HEAD 释放 Stage/shadow。
 */
@Mixin(EffectInstance.class)
public abstract class EffectInstanceMixin {
    // 主名=SRG、alias=mojmap（理由同 ShaderInstanceMixin——prod 直中/dev alias 私有命中）
    @Shadow(aliases = "programId") @Final private int f_108931_;
    @Shadow(aliases = "name") @Final private String f_108932_;
    @Shadow(aliases = "samplerNames") @Final private List<String> f_108926_;
    @Shadow(aliases = "uniforms") @Final private List<Uniform> f_108928_;
    @Shadow(aliases = "vertexProgram") @Final private EffectProgram f_108937_;
    @Shadow(aliases = "fragmentProgram") @Final private EffectProgram f_108938_;
    @Shadow(aliases = "attributeNames") @Final private List<String> f_108936_;

    @Inject(method = "<init>(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/lang/String;)V",
            at = @At("RETURN"))
    private void pom$build(ResourceManager provider, String effectName, CallbackInfo ci) {
        if (!PomPrograms.shouldCompile()) return;
        try {
            PomPrograms.build(provider, f_108932_, f_108931_, f_108926_, f_108928_,
                    ((ProgramInvoker) f_108937_).pom$getName(),
                    ((ProgramInvoker) f_108938_).pom$getName(),
                    f_108936_ != null ? f_108936_ : List.of("Position"),
                    "shaders/program/");
        } catch (Throwable t) {
            PomState.markKV("SHADER_BUILD_FAIL", f_108932_ + " ctor " + t);
        }
    }

    /** apply() 返点装箱：Uniform.upload 的 GL 调用已被 facade 吞，shadow 内是当前值。 */
    @Inject(method = "apply", at = @At("RETURN"))
    private void pom$pack(CallbackInfo ci) {
        if (!PomFacade.active()) return;
        try {
            PomPrograms.pack(f_108931_, f_108928_);
        } catch (Throwable t) {
            PomState.markKV("SHADER_PACK_FAIL", f_108932_ + " " + t);
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void pom$close(CallbackInfo ci) {
        try {
            PomPrograms.release(f_108931_);
        } catch (Throwable ignored) {
        }
    }
}
