package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** P2/m3：GlUniformFloat3v set 族记录进 PomGl 影子（u_RegionOffset）。 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.uniform.GlUniformFloat3v")
public abstract class GlUniformFloat3vMixin {
    @Inject(method = "set([F)V", at = @At("HEAD"), cancellable = true)
    private void pom$setArr(float[] v, CallbackInfo ci) {
        if (PomGl.ready()) {
            PomGl.setUniV(((GlUniformInvoker) this).pom$index(), v);
            ci.cancel();
        }
    }

    @Inject(method = "set(FFF)V", at = @At("HEAD"), cancellable = true)
    private void pom$set3(float x, float y, float z, CallbackInfo ci) {
        if (PomGl.ready()) {
            PomGl.setUni3(((GlUniformInvoker) this).pom$index(), x, y, z);
            ci.cancel();
        }
    }
}
