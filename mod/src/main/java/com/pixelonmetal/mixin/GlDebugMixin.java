package com.pixelonmetal.mixin;

import com.mojang.blaze3d.platform.GlDebug;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * GlDebug（KHR_debug）全关：NO_API 下这三个方法是该类仅有的运行期触面
 * （printDebugLog 由 debug 回调驱动，回调永不注册）。
 */
@Mixin(GlDebug.class)   // 目标方法是 vanilla 名（SRG m_* 重命名）——必须走 refmap

public abstract class GlDebugMixin {

    @Inject(method = "enableDebugCallback", at = @At("HEAD"), cancellable = true)
    private static void pom$noDebugCb(int verbosity, boolean sync, CallbackInfo ci) {
        ci.cancel();
    }

    @Inject(method = "isDebugEnabled", at = @At("HEAD"), cancellable = true)
    private static void pom$debugOff(CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }

    @Inject(method = "getLastOpenGlDebugMessages", at = @At("HEAD"), cancellable = true)
    private static void pom$emptyLog(CallbackInfoReturnable<List<String>> cir) {
        cir.setReturnValue(List.of());
    }
}
