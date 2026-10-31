package com.pixelonmetal;

/**
 * JNI 桥：Swift 侧导出见 src/main/swift/libpom.swift（@_cdecl Java_*）。
 * dylib 定位顺序：-Dpom.native=绝对路径 → java.library.path 的 pom → 跳过。
 */
public final class PomBridge {

    public enum State { UNLOADED, READY, FAILED }
    private static volatile State state = State.UNLOADED;
    private static volatile long layer = 0L;

    private PomBridge() {}

    public static State state() { return state; }
    public static long layer() { return layer; }

    public static synchronized void load() {
        if (state != State.UNLOADED) return;
        try {
            String explicit = System.getProperty("pom.native");
            if (explicit != null && !explicit.isBlank()) {
                System.load(explicit);
            } else {
                loadFromResource();
            }
            state = State.READY;
        } catch (Throwable t) {
            state = State.FAILED;
            t.printStackTrace();
        }
    }

    /** 从 jar 内 natives/libpom.dylib 抽取到临时文件后加载（生产形态同款）。 */
    private static void loadFromResource() throws Exception {
        try (var in = PomBridge.class.getResourceAsStream("/natives/libpom.dylib")) {
            if (in == null) { System.loadLibrary("pom"); return; }
            java.io.File tmp = java.io.File.createTempFile("libpom", ".dylib");
            tmp.deleteOnExit();
            java.nio.file.Files.copy(in, tmp.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tmp.setExecutable(true);
            System.load(tmp.getAbsolutePath());
        }
    }

    /** GLFW window handle → 附着 CAMetalLayer，返回 layer 地址（0=失败）。 */
    public static long attachToWindow(long glfwWindow) {
        if (state != State.READY || layer != 0L) return layer;
        long nsWindow = nativeGlfwCocoaWindow(glfwWindow);
        if (nsWindow == 0L) return 0L;
        layer = nativeAttachMetalLayer(nsWindow);
        return layer;
    }

    public static void presentSolid(float r, float g, float b) {
        if (state == State.READY && layer != 0L) {
            nativePresentSolid(layer, r, g, b);
        }
    }

    private static native long nativeGlfwCocoaWindow(long glfwWindow);
    private static native long nativeAttachMetalLayer(long nsWindow);
    private static native void nativePresentSolid(long layer, float r, float g, float b);
}
