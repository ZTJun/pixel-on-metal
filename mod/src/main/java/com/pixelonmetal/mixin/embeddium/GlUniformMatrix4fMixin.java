package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** P2/m3：GlUniformMatrix4f set 记录进 PomGl 影子（chunk UBO 数据源）。 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.uniform.GlUniformMatrix4f")
public abstract class GlUniformMatrix4fMixin {
    @Inject(method = "set(Lorg/joml/Matrix4fc;)V", at = @At("HEAD"), cancellable = true)
    private void pom$set(Matrix4fc v, CallbackInfo ci) {
        if (PomGl.ready()) {
            PomGl.setUniMat4(((GlUniformInvoker) this).pom$index(), v);
            ci.cancel();
        }
    }
}
