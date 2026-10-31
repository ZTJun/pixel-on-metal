package com.pixelonmetal.mixin;

import com.mojang.blaze3d.shaders.Program;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.pixelonmetal.diag.PomState;
import com.pixelonmetal.facade.PomFacade;
import com.pixelonmetal.shader.PomPrograms;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceProvider;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * 方案 A：ShaderInstance 级接线。
 * ctor(ResourceLocation) RETURN：GL 侧已走完 vanilla 流程（假 id/link/updateLocations 全被 facade 吞），
 * 此处用已填充的 samplerNames/uniforms（值容器对象级单源）+ 重读 vsh/fsh 源（moj_import 自内联）
 * 走 GLSL→SPIR-V→MSL 链，登记 BY_ID(programId)。
 * apply() RETURN：遍历 uniforms 把值 buffer 装箱进 shadow（时机②）。
 * close() HEAD：释放 Stage 引用 + shadow。
 * 门控：PomFacade.active()——gl 模式/桥 FAILED 不触发编译，vanilla GL 兜底不受影响。
 */
@Mixin(ShaderInstance.class)
public abstract class ShaderInstanceMixin {
    // 主名=SRG、alias=mojmap：prod 主名直中（alias 命中要求目标字段私有——mahoutsukai/CCL
    // 的 AT 把 programId/uniforms 放宽成 public/protected，正向 alias 会被「non-private
    // aliased」拒）；dev 经 alias 命中 vanilla 私有字段。两环境确定性。
    @Shadow(aliases = "programId") @Final private int f_173299_;
    @Shadow(aliases = "name") @Final private String f_173300_;
    @Shadow(aliases = "samplerNames") @Final private List<String> f_173329_;
    @Shadow(aliases = "uniforms") @Final private List<Uniform> f_173331_;
    @Shadow(aliases = "vertexProgram") @Final private Program f_173305_;
    @Shadow(aliases = "fragmentProgram") @Final private Program f_173306_;

    /** 主 ctor=ResourceLocation 版：Forge patch 原文实证——String 版内部
     *  `this(provider, new ResourceLocation(name), fmt)` 委托至此（ShaderInstance.java.patch），
     *  字段填充/updateLocations 全在 RL 版体内。注 RETURN 单点双覆盖：
     *  vanilla String 委托链 + CCL/BC CCShaderInstance 直调 RL 链（DE 审计 sk{program} 根因）。
     *  f_173300_ 已按 Forge 规则解析为 "modid:path"（非 minecraft ns）——readGlsl tryParse 兼容。
     *  门控=shouldCompile()（非 active()）——ctor 早于首帧 attach，bridge UNINIT 也要编译。 */
    @Inject(method = "<init>(Lnet/minecraft/server/packs/resources/ResourceProvider;Lnet/minecraft/resources/ResourceLocation;Lcom/mojang/blaze3d/vertex/VertexFormat;)V",
            at = @At("RETURN"))
    private void pom$build(ResourceProvider provider, ResourceLocation shaderLocation,
                           VertexFormat format, CallbackInfo ci) {
        if (!PomPrograms.shouldCompile()) return;
        try {
            PomPrograms.build(provider, f_173300_, f_173299_, f_173329_, f_173331_,
                    ((ProgramInvoker) f_173305_).pom$getName(),
                    ((ProgramInvoker) f_173306_).pom$getName(),
                    ((VertexFormatInvoker) format).pom$getElementAttributeNames(),
                    "shaders/core/");
        } catch (Throwable t) {
            PomState.markKV("SHADER_BUILD_FAIL", f_173300_ + " ctor " + t);
        }
    }

    /** apply() 返点装箱：Uniform.upload 的 GL 调用已被 facade 吞，shadow 内是当前值。 */
    @Inject(method = "apply", at = @At("RETURN"))
    private void pom$pack(CallbackInfo ci) {
        if (!PomFacade.active()) return;
        try {
            PomPrograms.pack(f_173299_, f_173331_);
        } catch (Throwable t) {
            PomState.markKV("SHADER_PACK_FAIL", f_173300_ + " " + t);
        }
    }

    /** close() 头部释放（clear() 由 close 调——先摘表再让 vanilla 清理 GL 假资源）。 */
    @Inject(method = "close", at = @At("HEAD"))
    private void pom$close(CallbackInfo ci) {
        try {
            PomPrograms.release(f_173299_);
        } catch (Throwable ignored) {
        }
    }
}
