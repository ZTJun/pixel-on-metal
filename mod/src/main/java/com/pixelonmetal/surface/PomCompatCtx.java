package com.pixelonmetal.surface;

import com.pixelonmetal.PomConfig;
import com.pixelonmetal.diag.PomState;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;

/**
 * GL 兼容上下文（noapi 限定）：主窗口保持 GLFW_NO_API/Metal，
 * 渲染线程另挂一个隐藏 4.1 core 上下文，给第三方 mod 的裸 GL 调用兜底
 * （ldlib/glCreateShader、flywheel caps 探测、GL 围栏等——探测/建对象不炸，
 * 其渲染输出到私有 FBO 不可见；主渲染零 GL 不变量不破）。
 * pom.gl.compatctx=0 可关（严格验证模式）。
 */
public final class PomCompatCtx {
    private static long win;

    private PomCompatCtx() {}

    /** Window.<init> RETURN 调用（noapi 下）：建隐藏 GL 窗 + makeContextCurrent + caps。 */
    public static void init() {
        if (win != 0) return;
        if (PomConfig.current().glContext() != PomConfig.GlContext.NOAPI) return;
        if ("0".equals(System.getProperty("pom.gl.compatctx"))) return;
        GLFW.glfwDefaultWindowHints();
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 1);
        GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
        GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_FORWARD_COMPAT, GL11C.GL_TRUE);
        win = GLFW.glfwCreateWindow(16, 16, "pom-compat", 0L, 0L);
        if (win == 0L) {
            PomState.markKV("COMPATCTX_FAIL", "createWindow");
            return;
        }
        long prev = GLFW.glfwGetCurrentContext();
        GLFW.glfwMakeContextCurrent(win);
        GL.createCapabilities();
        PomState.markKV("COMPATCTX", String.valueOf(GL11C.glGetString(GL11C.GL_VERSION)));
        // fmlearlydisplay 交接场景：DisplayWindow.setupMinecraftWindow 已把
        // 真实上下文绑到本线程——归还之，否则 display 侧 close()/framebuffer
        // 析构等 GL 调用会打到隐藏上下文。纯 NO_API 路径 prev==0 → 保持
        // 隐藏 ctx current（裸 GL 兜底语义不变）。
        if (prev != 0) GLFW.glfwMakeContextCurrent(prev);
    }
}
