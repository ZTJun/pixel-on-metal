package com.pixelonmetal.diag;

import com.pixelonmetal.PixelOnMetal;

/**
 * 结构化状态标记：POM_STATE:<name> [k=v ...] [t=<ms>]。
 * t0 于首个标记（通常 BRIDGE_OK）钉下；可 grep、可与脚本对时序。
 * 单写者假设不成立——日志器自带同步，本类只做 t0 竞态保护。
 */
public final class PomState {
    private static volatile long t0 = -1L;

    private PomState() {}

    public static void mark(String name) {
        PixelOnMetal.LOGGER.info("[pixelonmetal] POM_STATE:{} t={}", name, elapsed());
    }

    public static void markKV(String name, String kv) {
        PixelOnMetal.LOGGER.info("[pixelonmetal] POM_STATE:{} {} t={}", name, kv, elapsed());
    }

    private static long elapsed() {
        long now = System.nanoTime();
        long base = t0;
        if (base < 0) {
            synchronized (PomState.class) {
                if (t0 < 0) t0 = now;
                base = t0;
            }
        }
        return (now - base) / 1_000_000L;
    }
}
