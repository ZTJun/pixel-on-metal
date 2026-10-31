package com.pixelonmetal.mixin;

import com.mojang.blaze3d.platform.Window;
import com.pixelonmetal.surface.PomCompatCtx;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * NO_API 窗口接管（仅 pom.gl=noapi 时由 PomMixinPlugin 放行）：
 * ctor 内 GLFW_CLIENT_API → GLFW_NO_API；makeContextCurrent 与
 * GL.createCapabilities 一并中和——此后全机 GL 调用只能走
 * GlStateManager 拦截壳，漏一个就是崩溃（这正是壳完整性的实测）。
 */
@Mixin(Window.class)
public abstract class WindowNoApiMixin {

    @Redirect(method = "<init>", require = 1,
            at = @At(value = "INVOKE", remap = false,
                    target = "Lorg/lwjgl/glfw/GLFW;glfwWindowHint(II)V"))
    private void pom$windowHint(int hint, int value) {
        GLFW.glfwWindowHint(hint, hint == GLFW.GLFW_CLIENT_API ? GLFW.GLFW_NO_API : value);
    }

    @Redirect(method = "<init>", require = 1,
            at = @At(value = "INVOKE", remap = false,
                    target = "Lorg/lwjgl/glfw/GLFW;glfwMakeContextCurrent(J)V"))
    private void pom$noContext(long window) {
        // NO_API 窗口没有可绑定的 GL 上下文；原调用只会产生 GLFW_NO_API 噪音
    }

    @Redirect(method = "<init>", require = 1,
            at = @At(value = "INVOKE", remap = false,
                    target = "Lorg/lwjgl/opengl/GL;createCapabilities()Lorg/lwjgl/opengl/GLCapabilities;"))
    private GLCapabilities pom$noCaps() {
        // fmlearlydisplay 交接：DisplayWindow.setupMinecraftWindow 已把真实
        // GL 上下文绑到本线程（其内部 glfwMakeContextCurrent）——此时必须建
        // 真 caps，否则 periodicTick→renderThreadFunc 的 LWJGL GL 调用打向
        // 无 caps 线程即崩；纯 NO_API 自建窗路径（ctx==0）依旧返回 null。
        return GLFW.glfwGetCurrentContext() != 0 ? GL.createCapabilities() : null;
    }

    /** 窗口建完挂 GL 兼容上下文：第三方裸 GL 调（ldlib/flywheel/围栏探测）
     *  打向隐藏 4.1 上下文而非炸 JVM；主渲染仍零 GL。 */
    @Inject(method = "<init>", at = @At("RETURN"), require = 0)
    private void pom$compatCtx(CallbackInfo ci) {
        PomCompatCtx.init();
    }
}
