package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import me.jellysquid.mods.sodium.client.gl.buffer.GlBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** P2/m2a：GlUniformBlock.bindBuffer 中和（m3 → UBO 绑点路由）。 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.uniform.GlUniformBlock")
public abstract class GlUniformBlockMixin {
    @Inject(method = "bindBuffer", at = @At("HEAD"), cancellable = true)
    private void pom$bindUbo(GlBuffer buffer, CallbackInfo ci) {
        if (PomGl.ready()) ci.cancel();
    }
}
