package com.pixelonmetal.surface;

import com.pixelonmetal.PixelOnMetal;
import com.pixelonmetal.bridge.PomBridge;

/**
 * CAMetalLayer 生命周期包装（native 全在 PomBridge，见 §E2 命名约束）。
 * mode=1（addSublayer 共存）：GL 上下文存活期把 Metal 层叠加到窗口；
 * mode=0（replace）：NO_API 后整窗归 Metal。
 */
public final class PomSurface {
    private static volatile long layer = 0L;
    private static volatile int presentMode = 0; // vsync

    private PomSurface() {}

    public static long layer() { return layer; }

    /** 主线程语义由 native 侧 onMain 兜底，此处可渲染线程直调。 */
    public static boolean attach(long glfwWindow, int mode) {
        if (layer != 0 || glfwWindow == 0) return layer != 0;
        if (!PomBridge.init()) {
            PixelOnMetal.LOGGER.warn("[pixelonmetal] attach skipped: bridge state={}", PomBridge.state());
            return false;
        }
        long l = PomBridge.pomAttachLayer(glfwWindow, mode);
        if (l == 0) {
            PixelOnMetal.LOGGER.error("[pixelonmetal] pomAttachLayer failed: {} ({})",
                    PomBridge.pomLastErrorMessage(), PomBridge.pomLastError());
            return false;
        }
        layer = l;
        // -Dpom.colorspace：srgb=显式 sRGB（色度正确）；p3=DisplayP3（复现 vanilla GL
        // 在广色域屏上未管理内容被按 P3 解释的过饱和观感）；省略=nil（系统默认）。
        String cs = System.getProperty("pom.colorspace", "");
        if (!cs.isEmpty()) {
            int which = "srgb".equalsIgnoreCase(cs) ? 1 : "p3".equalsIgnoreCase(cs) ? 2 : 0;
            PomBridge.pomLayerSetColorSpace(l, which);
        }
        com.pixelonmetal.diag.PomState.markKV("LAYER_ATTACHED",
                "mode=" + mode + " layer=" + l + " cs=" + (cs.isEmpty() ? "nil" : cs));
        return true;
    }

    /** fbW/fbH = framebuffer 像素尺寸（window.getWidth()/getHeight()）。 */
    public static void onResize(int fbW, int fbH) {
        if (layer != 0) PomBridge.pomConfigureLayer(layer, fbW, fbH, presentMode);
    }

    public static void setPresentMode(int mode) {
        presentMode = mode;
        if (layer != 0) PomBridge.pomLayerSetDisplaySync(layer, mode == 0 ? 1 : 0);
    }
}
