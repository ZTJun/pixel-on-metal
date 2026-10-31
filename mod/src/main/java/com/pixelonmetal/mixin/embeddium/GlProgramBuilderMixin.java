package com.pixelonmetal.mixin.embeddium;

import com.pixelonmetal.compat.PomGl;
import com.pixelonmetal.facade.PomStats;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * P2/m2a：GlProgram$Builder redirect——glCreateProgram→伪 id；attach/link/
 * attrib/fragData 全中和但保留 Java 流程（log 判空、linkStatus 恒真、
 * GlProgram 对象正常产出）。m3：link 时触发真实 GLSL→MSL 链编译。
 */
@Mixin(targets = "me.jellysquid.mods.sodium.client.gl.shader.GlProgram$Builder")
public abstract class GlProgramBuilderMixin {

    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glCreateProgram()I"))
    private int pom$create() {
        return PomGl.ready() ? PomGl.allocId() : GL20C.glCreateProgram();
    }

    @Redirect(method = "attachShader", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glAttachShader(II)V"))
    private void pom$attach(int program, int shader) {
        if (PomGl.ready()) PomStats.hit("compat.progAttach");
        else GL20C.glAttachShader(program, shader);
    }

    @Redirect(method = "link", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glLinkProgram(I)V"))
    private void pom$link(int program) {
        if (PomGl.ready()) PomStats.hit("compat.progLink");
        else GL20C.glLinkProgram(program);
    }

    @Redirect(method = "link", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glGetProgramInfoLog(I)Ljava/lang/String;"))
    private String pom$linkLog(int program) {
        return PomGl.ready() ? "" : GL20C.glGetProgramInfoLog(program);
    }

    @Redirect(method = "link", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/platform/GlStateManager;glGetProgrami(II)I"))
    private int pom$linkStatus(int program, int pname) {
        return PomGl.ready() ? GL20C.GL_TRUE
                : com.mojang.blaze3d.platform.GlStateManager.glGetProgrami(program, pname);
    }

    @Redirect(method = "bindAttribute", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL20C;glBindAttribLocation(IILjava/lang/CharSequence;)V"))
    private void pom$bindAttrib(int program, int index, CharSequence name) {
        if (PomGl.ready()) PomGl.attribBinding(program, name.toString(), index);
        else GL20C.glBindAttribLocation(program, index, name);
    }

    @Redirect(method = "bindFragmentData", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL30C;glBindFragDataLocation(IILjava/lang/CharSequence;)V"))
    private void pom$bindFragData(int program, int index, CharSequence name) {
        if (PomGl.ready()) PomStats.hit("compat.fragData");
        else GL30C.glBindFragDataLocation(program, index, name);
    }
}
