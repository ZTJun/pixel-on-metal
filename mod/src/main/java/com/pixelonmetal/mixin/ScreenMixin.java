package com.pixelonmetal.mixin;

import com.pixelonmetal.diag.PomHot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * I-30 GUI 回归量测：Screen.renderWithTooltip 是 1.20.1 所有开屏
 * （背包/容器/书页等）的统一入口——scr 站直出 GUI 场景 draw 生成
 * 侧 wall-time，配合 POM_FR dEnc@N 分离「draw 数 vs 单 draw 价」。
 * 挂 renderWithTooltip 而非 render：子类覆写 render 不回 super，
 * 统一入口才不漏。
 */
@Mixin(Screen.class)
public abstract class ScreenMixin {

    private long pom$scr0;

    @Inject(method = "renderWithTooltip", at = @At("HEAD"))
    private void pom$scrHead(GuiGraphics g, int mx, int my, float pt,
                             CallbackInfo ci) {
        pom$scr0 = PomHot.t();
    }

    @Inject(method = "renderWithTooltip", at = @At("TAIL"))
    private void pom$scrTail(GuiGraphics g, int mx, int my, float pt,
                             CallbackInfo ci) {
        PomHot.te("scr", pom$scr0);
    }
}
