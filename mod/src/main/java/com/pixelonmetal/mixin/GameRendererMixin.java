package com.pixelonmetal.mixin;

import com.pixelonmetal.diag.PomHot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * I-30 瓶颈外延量测（POM_WT 上层站）：包整帧游戏渲染
 * GameRenderer.render——下辖 lvlR（LevelRenderer.renderLevel）与
 * scr（Screen.renderWithTooltip）两个子站。首轮 POM_WT 实测
 * pom 插桩面合计仅 ~1ms/帧 vs FT ~10ms，帧时大头在上游游戏侧；
 * gmR −（lvlR+scr+pom 各站）即剩余归因面。
 */
@Mixin(net.minecraft.client.renderer.GameRenderer.class)
public abstract class GameRendererMixin {

    private long pom$gm0;

    @Inject(method = "render", at = @At("HEAD"))
    private void pom$gmHead(float pt, long nano, boolean renderLevel,
                            CallbackInfo ci) {
        pom$gm0 = PomHot.t();
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void pom$gmTail(float pt, long nano, boolean renderLevel,
                            CallbackInfo ci) {
        PomHot.te("gmR", pom$gm0);
    }
}
