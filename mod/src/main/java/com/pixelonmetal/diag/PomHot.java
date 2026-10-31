package com.pixelonmetal.diag;

import com.pixelonmetal.PixelOnMetal;
import com.pixelonmetal.PomConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * P2d 前置探索：CPU 热点路径计数监控。
 *
 * 设计意图——PomStats 是全量常开计数（AtomicLong+CHM，验收口径、退出才 dump），
 * 本表专为「找最热函数」服务：周期增量 top-20 直接回答「这段窗口谁最热」，
 * 帧级均值行（draw/encRe/pipeSw/texBind/uboFlush）是批量化决策的直接输入
 * （draw:pass 比、pipeline 切换率、tex/UBO 下发率决定合批收益上限）。
 *
 * 开销模型——关闭（默认）：hit() 首行读 volatile ENABLED 即返 ≈ 一次 boolean
 * 判断（JNI 边界内联后趋零）；开启：一次 CHM 查键 + LongAdder++（无分配——
 * 站点名恒为类内字面量，不在热路径拼接）。与 PomStats 并存不合并：Stats 是
 * 验收基线不能加门，本表是可摘的探针层。
 *
 * flag（单一解析点 PomConfig）：
 *   -Dpom.hot=1|true     启用计数；缺省关
 *   -Dpom.hot.period=N   报告间隔帧，默认 600（≤0 回落默认）
 *
 * wall-time 采样（I-30 CPU 提交路径瓶颈取证）：t()/te(site,t0) 配对——
 * 开启时每站点两次 nanoTime（~40ns/对，24k draw/帧 ≈ +1ms 观察开销，
 * 诊断专用）；关闭时 t() 返 0、te() 首行即返。时间累计在 TIMES，
 * 计数复用 COUNTS（一次 te 记一次站点调用）。
 *
 * 输出（PomPresentLoop 帧末 tick(frame) 驱动，LOGGER.info 三行）：
 *   [pixelonmetal] POM_HOT f=<帧号> top20{<名>=<Δ>/<累计>,...} —— 本周期增量降序前 20
 *   [pixelonmetal] POM_FR  f=<帧号> draw=.. encRe=.. pipeSw=.. texBind=.. uboFlush=.. （/帧均值）
 *   [pixelonmetal] POM_WT  f=<帧号> wt{<名>=<ms/帧>@<次/帧>,...} —— 本周期 wall-time 降序前 15
 *
 * 站点命名约定：短稳定字面量。
 *   API 入口=GL 语义名（bindTex/texImg/bufData/useProg/bindFbo/vp/stateD…）；
 *   引擎内部=动作名（resolveTex/resolveBuf/fanExp/vaoDesc/cbNew/encEnd…）；
 *   上传链=up*（upTex/upEnqT/upEnqB/upStage/upFlush/upCpu）；
 *   帧级五键独占均值档：draw=真实编码 draw、encRe=pass 重开、pipeSw=pipeline
 *   实际切换下发、texBind=纹理实际下发、uboFlush=UBO 实际下发。
 */
public final class PomHot {
    private PomHot() {}

    /** 总开关（volatile——埋点内联后仍逐次读；留运行时翻转余地）。 */
    public static volatile boolean ENABLED = PomConfig.current().hot();
    private static final int PERIOD = PomConfig.current().hotPeriod();

    private static final ConcurrentHashMap<String, LongAdder> COUNTS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, LongAdder> TIMES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> PREV = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> PREV_T = new ConcurrentHashMap<>();
    private static long lastFrame = -1;

    /** 帧级均值档固定键（top 榜剔除，单独聚合 /帧）。 */
    private static final String[] FRAME_KEYS =
            {"draw", "encRe", "pipeSw", "texBind", "uboFlush"};

    /** 站点命中：关=一次 boolean 判断；开=CHM 查表+LongAdder++。 */
    public static void hit(String site) {
        if (!ENABLED) return;
        COUNTS.computeIfAbsent(site, k -> new LongAdder()).increment();
    }

    /** 批量加（chunk 批 draw 数、fan 展开索引数等量纲计数）。 */
    public static void add(String site, long n) {
        if (!ENABLED || n <= 0) return;
        COUNTS.computeIfAbsent(site, k -> new LongAdder()).add(n);
    }

    /** wall-time 起点：开启返 nanoTime，关闭返 0（te 对 0 首行即返——配对零成本）。 */
    public static long t() {
        return ENABLED ? System.nanoTime() : 0;
    }

    /** wall-time 计点：site 计一次调用 + 累计 (now-t0)ns。te 不带 hit——
     *  计数与时间在同一原子语义窗增长，top 榜/W_WT 共用 PREV 差分基线。 */
    public static void te(String site, long t0) {
        if (!ENABLED || t0 == 0) return;
        TIMES.computeIfAbsent(site, k -> new LongAdder()).add(System.nanoTime() - t0);
        COUNTS.computeIfAbsent(site, k -> new LongAdder()).increment();
    }

    /**
     * PresentLoop 帧末驱动：距上次报告 ≥PERIOD 帧 → 打增量 top-20 + 帧均值行。
     * 首次调用只钉基线（统计窗口从第二周期起，免启动尖峰污染首报）。
     */
    public static void tick(long frame) {
        if (!ENABLED) return;
        if (lastFrame < 0) { lastFrame = frame; return; }
        long frames = frame - lastFrame;
        if (frames < PERIOD) return;
        lastFrame = frame;

        // ---- 增量快照：同轮遍历更 PREV 并存 delta（PREV 先更新会自减为 0）----
        List<Map.Entry<String, long[]>> rows = new ArrayList<>(COUNTS.size());
        Map<String, Long> deltas = new HashMap<>();
        for (Map.Entry<String, LongAdder> e : COUNTS.entrySet()) {
            long total = e.getValue().sum();
            Long prev = PREV.put(e.getKey(), total);
            long delta = total - (prev != null ? prev : 0L);
            if (delta <= 0) continue;
            deltas.put(e.getKey(), delta);
            rows.add(Map.entry(e.getKey(), new long[]{delta, total}));
        }
        rows.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));

        // ---- 帧均值档（帧级五键；先于 top 行输出——批量化决策主读数）----
        StringBuilder fr = new StringBuilder(160);
        for (String k : FRAME_KEYS) {
            long delta = deltas.getOrDefault(k, 0L);
            if (fr.length() > 0) fr.append(' ');
            fr.append(k).append('=')
                    .append(String.format(java.util.Locale.ROOT, "%.2f", (double) delta / frames));
        }
        PixelOnMetal.LOGGER.info("[pixelonmetal] POM_FR f={} /frame{{{}}}", frame, fr);

        // ---- wall-time 档：TIMES 增量降序前 15（I-30 提交路径分段读数，
        //   格式 site=<ms/帧>@<次/帧>——ms 看总量占比、次均判单调/批量优化方向）----
        List<Map.Entry<String, long[]>> wtRows = new ArrayList<>(TIMES.size());
        for (Map.Entry<String, LongAdder> e : TIMES.entrySet()) {
            long total = e.getValue().sum();
            Long prev = PREV_T.put(e.getKey(), total);
            long delta = total - (prev != null ? prev : 0L);
            if (delta <= 0) continue;
            wtRows.add(Map.entry(e.getKey(), new long[]{delta}));
        }
        if (!wtRows.isEmpty()) {
            wtRows.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
            StringBuilder wt = new StringBuilder(240);
            int wn = 0;
            for (Map.Entry<String, long[]> e : wtRows) {
                if (wn++ >= 15) break;
                if (wt.length() > 0) wt.append(',');
                wt.append(e.getKey()).append('=')
                        .append(String.format(java.util.Locale.ROOT, "%.3f",
                                e.getValue()[0] / 1e6 / frames))
                        .append('@')
                        .append(String.format(java.util.Locale.ROOT, "%.0f",
                                (double) deltas.getOrDefault(e.getKey(), 0L) / frames));
            }
            PixelOnMetal.LOGGER.info("[pixelonmetal] POM_WT f={} wt{{}}", frame, wt);
        }

        StringBuilder sb = new StringBuilder(320);
        int n = 0;
        for (Map.Entry<String, long[]> e : rows) {
            if (isFrameKey(e.getKey())) continue;
            if (n++ >= 20) break;
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append('=')
                    .append(e.getValue()[0]).append('/').append(e.getValue()[1]);
        }
        PixelOnMetal.LOGGER.info("[pixelonmetal] POM_HOT f={} top20{{}}", frame, sb);
    }

    /** STATSDUMP_ME 直调：累计总量全量落日志（ENABLED=false 时计数表为空，
     *  只打表头——与增量 tick 不共享 PREV 基线，互不干扰）。 */
    public static void dump() {
        StringBuilder sb = new StringBuilder(400);
        int n = 0;
        for (Map.Entry<String, LongAdder> e : COUNTS.entrySet()) {
            if (n++ > 0) sb.append(',');
            sb.append(e.getKey()).append('=').append(e.getValue().sum());
        }
        PixelOnMetal.LOGGER.info("[pixelonmetal] POM_HOT_DUMP enabled={} counts{{{}}}", ENABLED, sb);
        StringBuilder wt = new StringBuilder(240);
        n = 0;
        for (Map.Entry<String, LongAdder> e : TIMES.entrySet()) {
            if (n++ > 0) wt.append(',');
            wt.append(e.getKey()).append('=').append(e.getValue().sum());
        }
        PixelOnMetal.LOGGER.info("[pixelonmetal] POM_HOT_DUMP times-ns{{{}}}", wt);
    }

    private static boolean isFrameKey(String k) {
        for (String f : FRAME_KEYS) if (f.equals(k)) return true;
        return false;
    }
}
