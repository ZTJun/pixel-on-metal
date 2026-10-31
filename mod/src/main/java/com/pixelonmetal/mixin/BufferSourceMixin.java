package com.pixelonmetal.mixin;

import com.pixelonmetal.diag.PomHot;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * I-30 瓶颈外延量测：BufferSource.endBatch(RenderType)——实体/BE/
 * 半透明等缓冲实际 flush 进渲染路径的点。no-arg endBatch() 内部
 * 亦逐类型委派本方法，单站即覆盖全部 flush（不重复计）。
 * 测得即「游戏侧 draw 生成后实际入 facade」的段耗时。
 * 注入面：双字面量 + remap=false（m_109912_ 为 prod SRG 名、
 * endBatch 为 dev 名——内层类 gen_refmap 未产出条目，同
 * ForgeLoadingOverlayMixin 先例的确定性做法）。
 */
@Mixin(MultiBufferSource.BufferSource.class)
public abstract class BufferSourceMixin {

    private long pom$b0;

    // prod srg jar 实证：类名全 Mojmap、成员名 SRG（m_109912_）。
    // desc 消歧必须——类内 m_109911_/m_173043_ 同为 ()V 重载群。
    @Inject(method = {"m_109912_(Lnet/minecraft/client/renderer/RenderType;)V",
            "endBatch(Lnet/minecraft/client/renderer/RenderType;)V"},
            at = @At("HEAD"), remap = false)
    private void pom$bHead(RenderType rt, CallbackInfo ci) {
        pom$b0 = PomHot.t();
    }

    @Inject(method = {"m_109912_(Lnet/minecraft/client/renderer/RenderType;)V",
            "endBatch(Lnet/minecraft/client/renderer/RenderType;)V"},
            at = @At("TAIL"), remap = false)
    private void pom$bTail(RenderType rt, CallbackInfo ci) {
        PomHot.te("endB", pom$b0);
    }
}
