package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** P2/m3：GlUniformFloat4v set 记录进 PomGl 影子（u_FogColor）。 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.uniform.GlUniformFloat4v")
public abstract class GlUniformFloat4vMixin {
    @Inject(method = "set([F)V", at = @At("HEAD"), cancellable = true)
    private void pom$setArr(float[] v, CallbackInfo ci) {
        if (PomGl.ready()) {
            PomGl.setUniV(((GlUniformInvoker) this).pom$index(), v);
            ci.cancel();
        }
    }
}
