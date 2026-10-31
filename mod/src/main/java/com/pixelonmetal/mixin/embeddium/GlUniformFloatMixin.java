package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** P2/m3：GlUniformFloat set 族记录进 PomGl 影子（u_FogStart/u_FogEnd）。 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.uniform.GlUniformFloat")
public abstract class GlUniformFloatMixin {
    @Inject(method = "set(Ljava/lang/Float;)V", at = @At("HEAD"), cancellable = true)
    private void pom$set(Float v, CallbackInfo ci) {
        if (PomGl.ready()) {
            PomGl.setUniFloat(((GlUniformInvoker) this).pom$index(), v);
            ci.cancel();
        }
    }

    @Inject(method = "setFloat(F)V", at = @At("HEAD"), cancellable = true)
    private void pom$setF(float v, CallbackInfo ci) {
        if (PomGl.ready()) {
            PomGl.setUniFloat(((GlUniformInvoker) this).pom$index(), v);
            ci.cancel();
        }
    }
}
