package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** P2/m3：GlUniformInt set 族记录进 PomGl 影子（u_FogShape/sampler unit）。 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.uniform.GlUniformInt")
public abstract class GlUniformIntMixin {
    @Inject(method = "set(Ljava/lang/Integer;)V", at = @At("HEAD"), cancellable = true)
    private void pom$set(Integer v, CallbackInfo ci) {
        if (PomGl.ready()) {
            PomGl.setUniInt(((GlUniformInvoker) this).pom$index(), v);
            ci.cancel();
        }
    }

    @Inject(method = "setInt(I)V", at = @At("HEAD"), cancellable = true)
    private void pom$setI(int v, CallbackInfo ci) {
        if (PomGl.ready()) {
            PomGl.setUniInt(((GlUniformInvoker) this).pom$index(), v);
            ci.cancel();
        }
    }
}
