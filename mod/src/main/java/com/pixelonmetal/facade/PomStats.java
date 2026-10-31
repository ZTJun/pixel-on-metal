package com.pixelonmetal.facade;

import com.pixelonmetal.PixelOnMetal;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** facade 调用计数（验收 grep 目标：POM facade calls）。 */
public final class PomStats {
    private static final ConcurrentHashMap<String, AtomicLong> COUNTS = new ConcurrentHashMap<>();

    public static void hit(String name) {
        COUNTS.computeIfAbsent(name, k -> new AtomicLong()).incrementAndGet();
    }

    // ---- 高频路径整型键空间（省每 draw 的 String 拼接+哈希；drawFbo./pass.f
    //  ~万/帧）。key = kind<<40 | id；kind: 1=drawFbo, 2=pass.f.load, 3=pass.f.clear。
    private static final ConcurrentHashMap<Long, AtomicLong> PAIR =
            new ConcurrentHashMap<>();

    public static void hitDrawFbo(int fbo) {
        PAIR.computeIfAbsent((1L << 40) | (fbo & 0xffffffffL), k -> new AtomicLong())
                .incrementAndGet();
    }

    public static void hitPassFbo(int fbo, boolean clear) {
        PAIR.computeIfAbsent(((clear ? 3L : 2L) << 40) | (fbo & 0xffffffffL),
                k -> new AtomicLong()).incrementAndGet();
    }

    /** 字节/量累计（分配归因：bufAlloc.<src>=创建总字节）。 */
    public static void add(String name, long n) {
        COUNTS.computeIfAbsent(name, k -> new AtomicLong()).addAndGet(n);
    }

    /** 首命中返 true（一次性日志门；仍计入 COUNTS）。 */
    public static boolean hitOnce(String name) {
        return COUNTS.computeIfAbsent(name, k -> new AtomicLong())
                .incrementAndGet() == 1;
    }

    public static long total() {
        long t = 0;
        for (AtomicLong v : COUNTS.values()) t += v.get();
        return t;
    }

    public static long get(String name) {
        AtomicLong v = COUNTS.get(name);
        return v != null ? v.get() : 0;
    }

    /** I-5 取证：GL 名删除事件计数上限（防爆日志）。 */
    private static final java.util.concurrent.atomic.AtomicInteger DEL_LOGGED =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * I-5 取证：记录一次 GL 对象删除的 id + 外部调用帧指纹。
     * 跳过本 mod/GL 门面/RenderSystem/lwjgl 帧，前若干帧即真实调用者。
     * -Dpom.deltrace 门控（默认关）：getStackTrace 每次删除 ~10-50µs，
     * chunk VBO 流式删载期真成本；取证完成，留钩供复现。
     */
    private static final boolean DELTRACE = Boolean.parseBoolean(
            System.getProperty("pom.deltrace", "false"));
    public static void delTrace(String kind, int id) {
        if (!DELTRACE || DEL_LOGGED.incrementAndGet() > 600) return;
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        StringBuilder sb = new StringBuilder(220);
        int n = 0;
        for (StackTraceElement e : st) {
            String c = e.getClassName();
            if (c.startsWith("java.lang.Thread") || c.contains("pixelonmetal")
                    || c.contains("GlStateManager") || c.contains("RenderSystem")
                    || c.contains("lwjgl")) continue;
            sb.append(" <- ").append(c).append('.').append(e.getMethodName())
                    .append(':').append(e.getLineNumber());
            if (++n >= 6) break;
        }
        PixelOnMetal.LOGGER.warn("[pixelonmetal] POM_DEL {} id={}{}", kind, id, sb);
    }

    /** prefix 前缀的键值对紧凑串（HB 行内嵌 chunk 诊断段）。 */
    public static String segment(String prefix) {
        StringBuilder sb = new StringBuilder(64);
        for (Map.Entry<String, AtomicLong> e : COUNTS.entrySet()) {
            if (!e.getKey().startsWith(prefix)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey(), prefix.length(), e.getKey().length())
                    .append('=').append(e.getValue().get());
        }
        // 整型键空间并入同名前缀（drawFbo./pass.f 输出形态不变）
        if ("drawFbo.".equals(prefix) || "pass.f".equals(prefix)) {
            boolean df = "drawFbo.".equals(prefix);
            for (Map.Entry<Long, AtomicLong> e : PAIR.entrySet()) {
                int kind = (int) (e.getKey() >>> 40);
                if (df ? kind != 1 : kind < 2) continue;
                if (sb.length() > 0) sb.append(',');
                if (!df) sb.append("f");
                sb.append(e.getKey().intValue());
                if (kind == 3) sb.append(".clear");
                else if (kind == 2) sb.append(".load");
                sb.append('=').append(e.getValue().get());
            }
        }
        return sb.toString();
    }

    public static void dump() {
        StringBuilder sb = new StringBuilder(256).append("[pixelonmetal] POM facade calls: {");
        boolean first = true;
        for (Map.Entry<String, AtomicLong> e : COUNTS.entrySet()) {
            if (!first) sb.append(", ");
            sb.append(e.getKey()).append('=').append(e.getValue().get());
            first = false;
        }
        for (Map.Entry<Long, AtomicLong> e : PAIR.entrySet()) {
            int kind = (int) (e.getKey() >>> 40);
            if (!first) sb.append(", ");
            sb.append(kind == 1 ? "drawFbo." : "pass.f").append(e.getKey().intValue());
            if (kind == 3) sb.append(".clear");
            else if (kind == 2) sb.append(".load");
            sb.append('=').append(e.getValue().get());
            first = false;
        }
        PixelOnMetal.LOGGER.info(sb.append('}').toString());
    }
}
