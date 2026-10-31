package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.lwjgl.opengl.GL30C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * P2/m2 替身基建：GlVertexArray.<init> 内 `glGenVertexArrays()` → 伪 id。
 * 同 GlBufferCtorMixin 门控语义。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.array.GlVertexArray")
public abstract class GlVertexArrayCtorMixin {
    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL30C;glGenVertexArrays()I"))
    private int pom$fakeVaoGen() {
        return PomGl.ready() ? PomGl.allocId() : GL30C.glGenVertexArrays();
    }
}
