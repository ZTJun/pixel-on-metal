package com.pixelonmetal.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.pixelonmetal.surface.PomPresentLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * flipFrame 内的 glfwSwapBuffers → PomPresentLoop.flipFrame。
 * vanilla 顺序（BufferBuilder.clear→poll）由 flipFrame 自身保留。
 */
@Mixin(RenderSystem.class)
public abstract class RenderSystemMixin {

    @Redirect(
        method = "flipFrame(J)V",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V"),
        require = 1
    )
    // window 即 glfwSwapBuffers 的实参（= flipFrame 的 window 形参）；enclosing 形参同值，故不接收
    private static void pom$swapBuffers(long window) {
        PomPresentLoop.flipFrame(window);
    }
}
