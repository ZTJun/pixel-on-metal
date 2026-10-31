package com.pixelonmetal.mixin.embeddium;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * P2 m1 共存底线：SodiumGameOptionPages.advanced() 构建期调
 * MappedStagingBuffer.isSupported(RenderDevice.INSTANCE)——触碰 INSTANCE
 * 触发 GLRenderDevice clinit → DeviceFunctions→pickBest→GL.getCapabilities()
 * NPE 链（NO_API 下开视频设置页必炸）。
 * 处置：isSupported 恒 false——PERSISTENT_MAPPING 选项灰显，INSTANCE
 * 永不物化（mixin.core 关闭下 RenderRegionManager 不走 staging 选型，
 * 语义零损失）。Mapped staging 的 Metal 语义对应物（shared 直写 +
 * MTLSharedEvent 回收）见 docs/research/p2-integration-plan.md m4。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.arena.staging.MappedStagingBuffer",
        remap = false)
public abstract class MappedStagingBufferMixin {

    @Inject(method = "isSupported(Lme/jellysquid/mods/sodium/client/gl/device/RenderDevice;)Z",
            at = @At("HEAD"), cancellable = true, remap = false)
    private static void pom$stagingUnsupported(CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }
}
