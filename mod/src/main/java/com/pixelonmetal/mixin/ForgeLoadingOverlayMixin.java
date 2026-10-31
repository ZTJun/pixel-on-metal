package com.pixelonmetal.mixin;

import com.pixelonmetal.diag.PomState;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.server.packs.resources.ReloadInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * P2d 加载进度（日志通道·FML 补面）：ATM9 启动期渲染的是
 * ForgeLoadingOverlay（全覆写 render 不回 super）→ LoadingOverlay
 * 上的 prog 标记在 FML 窗口内不触发，需在本类另挂一份同款节流。
 *
 * 命名陷阱定案（两次 prod 实测）：
 * - render 覆写自 MC，prod 名被 SRG 化为 m_88315_；
 * - method 双字面量 + remap=false：prod 中 m_88315_、dev 中
 *   render，绕开 refmap 对 Forge 类的层级解析不确定性；
 * - reload 是本类自有字段（Forge 源码名两侧一致），remap=false。
 *
 * ProgressMeter 路线否决：net.minecraftforge.fml.loading.* 属
 * fmlloader（launcher 类加载域），mixin 变换域外、静默不 apply——
 * Forge 侧覆盖只能挂在 transformer 域的本 overlay 类上。
 * 画面侧无需补：Forge 自绘进度条已覆盖 FML 期，本 mixin 只产
 * LOADPHASE prog=NN% 日志（与 vanilla 通道同构、实例级节流）。
 */
@Mixin(targets = "net.minecraftforge.client.loading.ForgeLoadingOverlay",
        remap = false)
public abstract class ForgeLoadingOverlayMixin {

    @Shadow(remap = false)
    private ReloadInstance reload;

    private long pom$lastMark = -1;
    private int pom$lastPct = -1;

    @Inject(method = {"m_88315_", "render"}, at = @At("HEAD"),
            remap = false)
    private void pom$fmlProg(GuiGraphics g, int mx, int my, float pt,
                             CallbackInfo ci) {
        // ReloadInstance 为接口——@Invoker 生 invokevirtual 致 ICCE，
        // 走 PomReload 反射双名（PomPackIds 同款，prod 实证）
        int pct = Math.round(
                com.pixelonmetal.diag.PomReload.actualProgress(reload) * 100f);
        long now = System.currentTimeMillis();
        if (pct < pom$lastPct) { pom$lastPct = -1; pom$lastMark = -1; } // 二次 reload 重置
        if (pct == pom$lastPct || now - pom$lastMark < 500) return;
        pom$lastPct = pct;
        pom$lastMark = now;
        PomState.markKV("LOADPHASE", "prog=" + pct + "%");
    }
}
