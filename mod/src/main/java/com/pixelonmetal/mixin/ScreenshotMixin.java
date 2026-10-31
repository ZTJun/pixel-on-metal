package com.pixelonmetal.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.pixelonmetal.facade.PomDrawEngine;
import net.minecraft.client.Screenshot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.File;
import java.util.function.Consumer;

/**
 * F2 截图同步取证：所有截图路径汇聚于 _grab——HEAD arm 下一帧 guidump，
 * PNG 证据与顶点/状态 dump 天然同屏配对（免 touch GUIDUMP_ME 终端往返）。
 * 只 arm 不干预截图本体（无回调改写，截图功能不受影响）。
 */
@Mixin(Screenshot.class)
public abstract class ScreenshotMixin {

    @Inject(method = "_grab(Ljava/io/File;Ljava/lang/String;Lcom/mojang/blaze3d/pipeline/RenderTarget;Ljava/util/function/Consumer;)V",
            at = @At("HEAD"), require = 0)
    private static void pom$armGuiDump(File dir, String name, RenderTarget fb,
                                       Consumer<?> consumer, CallbackInfo ci) {
        PomDrawEngine.armGuiDump(PomDrawEngine.frameNo);
    }
}
