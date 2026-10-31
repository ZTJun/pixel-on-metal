package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;
import me.jellysquid.mods.sodium.client.gl.functions.BufferStorageFunctions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * P2/m2 clinit 炸弹守卫：pickBest → NONE。
 * DeviceFunctions 构造在 RenderDevice.INSTANCE clinit 内调 pickBest →
 * device.getCapabilities() → GL.getCapabilities()——NO_API 下此处直接抛异常，
 * INSTANCE 类初始化即崩。中和为 NONE：staging/persistent-mapping 全链自愈
 * （isSupported 判 NONE；createBufferStorage 路径不被选择）。
 */
@Mixin(BufferStorageFunctions.class)
public abstract class BufferStorageFunctionsMixin {
    @Inject(method = "pickBest", at = @At("HEAD"), cancellable = true)
    private static void pom$noStorage(RenderDevice device,
                                      CallbackInfoReturnable<BufferStorageFunctions> cir) {
        if (PomGl.ready()) cir.setReturnValue(BufferStorageFunctions.NONE);
    }
}
