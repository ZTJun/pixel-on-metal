package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL32C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * P2/m2a：GlProgram 外层方法 redirect——bind/unbind/delete/绑点全部中和；
 * bindUniform 返按名分配的伪 location（m3 由 PomChunkProgram shadow 消费）；
 * bindUniformBlock 记录 binding→program 关联供 UBO 路由。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.GlProgram")
public abstract class GlProgramMixin {

    @Redirect(method = "bind", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glUseProgram(I)V"))
    private void pom$use(int program) {
        if (!PomGl.ready()) GL20C.glUseProgram(program);
        else PomGl.bindProgram(program);
    }

    @Redirect(method = "unbind", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glUseProgram(I)V"))
    private void pom$unuse(int program) {
        if (!PomGl.ready()) GL20C.glUseProgram(program);
        else PomGl.bindProgram(0);
    }

    @Redirect(method = "delete", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glDeleteProgram(I)V"))
    private void pom$del(int program) {
        if (PomGl.ready()) { PomGl.release(program); PomGl.releaseProgramUniforms(program); }
        else GL20C.glDeleteProgram(program);
    }

    @Redirect(method = "bindUniform", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glGetUniformLocation(ILjava/lang/CharSequence;)I"))
    private int pom$uniformLoc(int program, CharSequence name) {
        return PomGl.ready() ? PomGl.uniformIndex(program, name.toString())
                : GL20C.glGetUniformLocation(program, name);
    }

    @Redirect(method = "bindUniformBlock", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL32C;glGetUniformBlockIndex(ILjava/lang/CharSequence;)I"))
    private int pom$blockIndex(int program, CharSequence name) {
        return PomGl.ready() ? PomGl.uniformIndex(program, "ublock:" + name)
                : GL32C.glGetUniformBlockIndex(program, name);
    }

    @Redirect(method = "bindUniformBlock", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL32C;glUniformBlockBinding(III)V"))
    private void pom$blockBind(int program, int index, int bindingPoint) {
        if (PomGl.ready()) PomGl.uboBinding(program, index, bindingPoint);
        else GL32C.glUniformBlockBinding(program, index, bindingPoint);
    }
}
