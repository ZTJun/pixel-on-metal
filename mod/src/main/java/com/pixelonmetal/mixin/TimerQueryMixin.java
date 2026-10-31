package com.pixelonmetal.mixin;

import com.mojang.blaze3d.systems.TimerQuery;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * TimerQuery（GL_TIME_ELAPSED）断根：getInstance 恒 empty →
 * 全部 beginProfile/endProfile 调用点经 ifPresent 自然短路。
 */
@Mixin(TimerQuery.class)   // getInstance→m_231140_（SRG 重命名）——走 refmap

public abstract class TimerQueryMixin {

    @Inject(method = "getInstance", at = @At("HEAD"), cancellable = true)
    private static void pom$noTimer(CallbackInfoReturnable<Optional<TimerQuery>> cir) {
        cir.setReturnValue(Optional.empty());
    }
}
