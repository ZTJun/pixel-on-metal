package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.lwjgl.opengl.GL20C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * P2/m2 替身基建：GlBuffer.<init> 内 `glGenBuffers()` → 伪 id 分配。
 * 门控=PomGl.ready()（桥 READY ⟺ metal 后端激活）：gl 回退模式下放行真调用，
 * Embeddium 正常渲染不受干扰。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.buffer.GlBuffer")
public abstract class GlBufferCtorMixin {
    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glGenBuffers()I"))
    private int pom$fakeBufGen() {
        return PomGl.ready() ? PomGl.allocId() : GL20C.glGenBuffers();
    }
}
