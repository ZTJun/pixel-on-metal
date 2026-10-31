package com.pixelonmetal.mixin.embeddium;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * P2 m1 共存底线：Embeddium 视频设置页构建期的裸 GL 探测，
 * NO_API 下开启页面即 NPE——performance() 的 supportsNoErrorContext()
 * 直调 GL.getCapabilities()（NO_API 返 null→NPE）。
 * 处置：恒 false（noErrorContext 选项灰显）。目标为 embeddium 命名空间
 * （非混淆），targets 用字符串形式（编译期无依赖）。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gui.SodiumGameOptionPages", remap = false)
public abstract class SodiumGameOptionPagesMixin {

    @Inject(method = "supportsNoErrorContext()Z", at = @At("HEAD"),
            cancellable = true, remap = false)
    private static void pom$noErrorContextOff(CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }
}
