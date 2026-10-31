package com.pixelonmetal.mixin;

import com.pixelonmetal.diag.PomState;
import net.minecraft.client.ResourceLoadStateTracker;
import net.minecraft.server.packs.PackResources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * P2d 加载进度可见性（日志通道）：资源 reload 阶段边界标记。
 * startReload 第二参实为 List<PackResources>（vanilla 自己也只取
 * packId 填崩溃报告「Packs」栏——曾误作监听器名册致 GTCEu
 * GTDynamicResourcePack ClassCastException），报「哪些包在装」。
 * finishReload 收口。LOADPHASE prog 段由 LoadingOverlayMixin 每帧轮询产出。
 */
@Mixin(ResourceLoadStateTracker.class)
public abstract class ResourceLoadStateTrackerMixin {

    // packId() 在 prod 的 SRG 名是 m_5542_（srg jar javap 实证），
    // 合并进目标类的 handler 体内直调 packId 依赖 remap 改写
    // （实测 NoSuchMethodError）——改走 diag.PomPackIds 的 invokestatic
    // （helper 必须在 mixin 包外，包内类引用会炸 IllegalClassLoadError），
    // 内部反射双名兜底，对 remap 零依赖。
    @Inject(method = "startReload", at = @At("HEAD"))
    private void pom$loadPhaseStart(ResourceLoadStateTracker.ReloadReason reason,
                                    List<PackResources> packs,
                                    CallbackInfo ci) {
        StringBuilder names = new StringBuilder(256);
        int n = packs.size();
        int cap = Math.min(n, 24);
        for (int i = 0; i < cap; i++) {
            if (i > 0) names.append(',');
            names.append(com.pixelonmetal.diag.PomPackIds.of(packs.get(i)));
        }
        if (n > cap) names.append(",+").append(n - cap).append("more");
        PomState.markKV("LOADPHASE", "start reason=" + reason
                + " n=" + n + " names=" + names);
    }

    @Inject(method = "finishReload", at = @At("HEAD"))
    private void pom$loadPhaseDone(CallbackInfo ci) {
        PomState.markKV("LOADPHASE", "done");
    }

    @Inject(method = "startRecovery", at = @At("HEAD"))
    private void pom$loadPhaseRecover(Throwable t, CallbackInfo ci) {
        PomState.markKV("LOADPHASE", "recover " + t);
    }
}
