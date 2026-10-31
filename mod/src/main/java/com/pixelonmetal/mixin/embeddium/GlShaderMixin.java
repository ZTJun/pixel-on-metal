package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.lwjgl.opengl.GL20C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * P2/m2a：GlShader 全 GL 调用点 redirect——保留构造流程与字段赋值，
 * GL 指令换成伪 id/noop/恒真。m3 起 fakeId→PomChunkProgram 编译产物映射。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.GlShader")
public abstract class GlShaderMixin {

    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glCreateShader(I)I"))
    private int pom$create(int type) {
        return PomGl.ready() ? PomGl.allocId() : GL20C.glCreateShader(type);
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lme/jellysquid/mods/sodium/client/gl/shader/ShaderWorkarounds;safeShaderSource(ILjava/lang/CharSequence;)V"))
    private void pom$src(int handle, CharSequence src) {
        if (!PomGl.ready()) GL20C.glShaderSource(handle, src);
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glCompileShader(I)V"))
    private void pom$compile(int handle) {
        if (!PomGl.ready()) GL20C.glCompileShader(handle);
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glGetShaderInfoLog(I)Ljava/lang/String;"))
    private String pom$log(int handle) {
        return PomGl.ready() ? "" : GL20C.glGetShaderInfoLog(handle);
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/platform/GlStateManager;glGetShaderi(II)I"))
    private int pom$status(int handle, int pname) {
        return PomGl.ready() ? GL20C.GL_TRUE
                : com.mojang.blaze3d.platform.GlStateManager.glGetShaderi(handle, pname);
    }

    @Redirect(method = "delete", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glDeleteShader(I)V"))
    private void pom$del(int handle) {
        if (PomGl.ready()) PomGl.release(handle); else GL20C.glDeleteShader(handle);
    }
}
