package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomCommandList;
import com.pixelonmetal.compat.PomGl;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.gl.device.GLRenderDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * P2/m2 接管缝：GLRenderDevice.createCommandList → PomCommandList。
 * HEAD 注入短路 checkDeviceActive（我们的 CommandList 不依赖 isActive
 * 门闸）；PomGl.ready() 守内——gl 回退时放行原实现。
 */
@Mixin(GLRenderDevice.class)
public abstract class GLRenderDeviceMixin {
    @Inject(method = "createCommandList", at = @At("HEAD"), cancellable = true)
    private void pom$commandList(CallbackInfoReturnable<CommandList> cir) {
        if (PomGl.ready()) cir.setReturnValue(new PomCommandList());
    }
}
