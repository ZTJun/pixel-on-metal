package com.pixelonmetal.facade;

import com.pixelonmetal.PixelOnMetal;

/**
 * 停顿探针：已知冷路径（MSL 编译/pipeline 建态）与帧间隔 spike 的实测计时。
 * 阈值命中 → PomStats 计数（进 HB）+ 前 LOG_LIMIT 次 INFO 明细（防日志风暴）。
 * 开销：两次 nanoTime 仅发生在冷路径或每帧一次，热路径零成本。
 */
public final class PomStall {
    private static final long OP_THRESH_NS = 8_000_000L;   // 单次调用 ≥8ms 记
    private static final long FRAME_THRESH_NS = 50_000_000L; // 帧间隔 ≥50ms 记
    private static final int LOG_LIMIT = 24;
    private static int logged = 0;
    private static final long[] RING = new long[512]; // 帧间隔环形缓冲（分位数源）
    private static int head = 0, count = 0;

    private PomStall() {}

    public static long begin() { return System.nanoTime(); }

    public static void end(long t0, String op) {
        long dt = System.nanoTime() - t0;
        if (dt >= OP_THRESH_NS) {
            PomStats.hit("stall." + op);
            if (logged < LOG_LIMIT) {
                logged++;
                PixelOnMetal.LOGGER.info("[pixelonmetal] STALL {} {}ms",
                        op, String.format("%.1f", dt / 1e6));
            }
        }
    }

    /** flipFrame 每帧一次：帧间隔 spike——加载期 MSL 编译/reload 波的可视化。 */
    public static void frameDelta(long dtNs, long frame, boolean inWorld) {
        RING[head] = dtNs; head = (head + 1) & (RING.length - 1);
        if (count < RING.length) count++;
        if (dtNs >= FRAME_THRESH_NS) {
            PomStats.hit("stall.frame");
            if (logged < LOG_LIMIT) {
                logged++;
                PixelOnMetal.LOGGER.info("[pixelonmetal] FRAME_STALL {}ms frame={} {}",
                        String.format("%.1f", dtNs / 1e6), frame,
                        inWorld ? "world" : "loading");
            }
        }
    }

    /**
     * 近 512 帧的分位数（HB 周期调用）：p50/p99 帧时 + 1%low
     * （=最慢 1% 帧的平均帧率——盯卡顿看它比平均 FPS 诚实）。
     * 512-long 排序每 300 帧一次，成本可忽略。
     */
    public static String percentiles() {
        if (count == 0) return "n=0";
        long[] s = java.util.Arrays.copyOf(RING, count);
        java.util.Arrays.sort(s);
        int n1 = Math.max(1, count / 100);
        double worst = 0;
        for (int i = count - n1; i < count; i++) worst += s[i];
        double low1fps = 1e9 / (worst / n1);
        return String.format("p50=%.1fms p99=%.1fms 1%%low=%.0ffps n=%d",
                s[count / 2] / 1e6, s[(int) (count * 0.99)] / 1e6, low1fps, count);
    }
}
