package com.pixelonmetal;

import java.util.Set;
import java.util.function.Function;

/**
 * Task 8 门控配置：-Dpom.* 系统属性的单一解析点。
 *
 *   pom.backend=gl|metal    默认 metal；gl = 全部 mixin 拒注，vanilla GL 直通
 *   pom.gl=keep|noapi       默认 keep（共存）；noapi = GLFW_NO_API 窗口，GL 上下文不存在
 *   pom.selftest=1|true     attach 成功后跑 PomSelfTest
 *   pom.watermark=1|true    present pass 角落 32×32 水印
 *   pom.dumpframes=N        每 N 帧 pomDebugDumpTex → run/pom-dump/
 *   pom.exitafter=N         第 N 帧后 Minecraft.stop()（程序化验收用）
 *   pom.allchangedat=N      第 N 帧调 levelRenderer.allChanged()（I-5 无人值守
 *                           复现钩：渲染距离 Apply 的同一终点）
 *   pom.attach.fail=1       阴性对照：attach 返回失败，验证检测链
 *   pom.natives.dir=<dir>   dylib 覆写目录（PomBridge 消费）
 *   pom.compat.embeddium=on|off|auto  默认 auto（探测 embeddium 在场才注入
 *                           compat 组）；off 强制拒注（调试隔离用）
 *   pom.sync=1|true         金标准慢路径：每帧 commit 后 waitUntilCompleted 等价
 *                           （event wait 本帧信号）——时序嫌疑排除器（P2 决策树 0 步）
 *   pom.deltrace=1|true     I-5 删除调用者取证（WARN+栈帧/次，上限600）——
 *                           默认关：getStackTrace 在 chunk 流式删载期是真成本
 *   pom.hot=1|true          P2d：CPU 热点路径计数（PomHot；默认关≈零开销——
 *                           每埋点仅一次 volatile boolean 判断）
 *   pom.hot.period=N        PomHot 报告间隔帧（默认 600；≤0 回落默认）
 *   pom.guidumptex=1|true   I-26 纹理内容取证：guidump 帧内每唯一绑定纹理落
 *                           texdump-<glid>-<WxH>.png（PomDrawEngine 直读，不走
 *                           本类——dump 帧专用，默认关）
 *   —— guidump 本体无 flag：F2/GUIDUMP_ME 触发，帧内全量 draw 落
 *      guidump-<frame>.log + annotated-<frame>.png（I-28 id/bbox/调用栈）
 */
public final class PomConfig {

    public enum Backend { GL, METAL }
    public enum GlContext { KEEP, NOAPI }

    /** 仅 pom.gl=noapi 时才注入的 mixin 族（杀 GL 上下文，keep 下注入即炸）。 */
    private static final Set<String> NOAPI_MIXINS = Set.of(
            "com.pixelonmetal.mixin.WindowNoApiMixin",
            "com.pixelonmetal.mixin.GlDebugMixin",
            "com.pixelonmetal.mixin.TimerQueryMixin");

    private final Backend backend;
    private final GlContext glContext;
    private final boolean selftest;
    private final boolean watermark;
    private final boolean attachFail;
    private final int dumpFrames;
    private final int exitAfter;
    private final int allChangedAt;
    private final boolean sync;
    private final boolean hot;
    private final int hotPeriod;

    private PomConfig(Backend backend, GlContext glContext, boolean selftest,
                      boolean watermark, boolean attachFail, int dumpFrames, int exitAfter,
                      int allChangedAt, boolean sync, boolean hot, int hotPeriod) {
        this.backend = backend;
        this.glContext = glContext;
        this.selftest = selftest;
        this.watermark = watermark;
        this.attachFail = attachFail;
        this.dumpFrames = dumpFrames;
        this.exitAfter = exitAfter;
        this.allChangedAt = allChangedAt;
        this.sync = sync;
        this.hot = hot;
        this.hotPeriod = hotPeriod;
    }

    public static PomConfig from(Function<String, String> prop) {
        Backend backend = "gl".equalsIgnoreCase(prop.apply("pom.backend"))
                ? Backend.GL : Backend.METAL;
        GlContext gl = "noapi".equalsIgnoreCase(prop.apply("pom.gl"))
                ? GlContext.NOAPI : GlContext.KEEP;
        return new PomConfig(backend, gl,
                truthy(prop.apply("pom.selftest")),
                truthy(prop.apply("pom.watermark")),
                truthy(prop.apply("pom.attach.fail")),
                parseNonNegInt(prop.apply("pom.dumpframes")),
                parseNonNegInt(prop.apply("pom.exitafter")),
                parseNonNegInt(prop.apply("pom.allchangedat")),
                truthy(prop.apply("pom.sync")),
                truthy(prop.apply("pom.hot")),
                parseNonNegInt(prop.apply("pom.hot.period")));
    }

    private static volatile PomConfig current;

    /** mixin plugin 在 mod 构造前就可能问配置——懒加载即可。 */
    public static PomConfig current() {
        PomConfig c = current;
        if (c == null) {
            synchronized (PomConfig.class) {
                if (current == null) current = from(System::getProperty);
                c = current;
            }
        }
        return c;
    }

    private static boolean truthy(String v) {
        return v != null && (v.equals("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("yes"));
    }

    private static int parseNonNegInt(String v) {
        if (v == null) return 0;
        try {
            return Math.max(0, Integer.parseInt(v.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public Backend backend() { return backend; }
    public GlContext glContext() { return glContext; }
    public boolean selftest() { return selftest; }
    public boolean watermark() { return watermark; }
    public boolean attachFail() { return attachFail; }
    public int dumpFrames() { return dumpFrames; }
    public int exitAfter() { return exitAfter; }
    /** pom.allchangedat=N：第 N 帧触发 levelRenderer.allChanged()（I-5 复现钩）。 */
    public int allChangedAt() { return allChangedAt; }
    /** pom.sync=1：帧提交后同步等 GPU（调试金标准慢路径）。 */
    public boolean sync() { return sync; }
    /** pom.hot=1：PomHot 热点计数启用（默认关——埋点退化为一次 boolean 判断）。 */
    public boolean hot() { return hot; }
    /** pom.hot.period=N：PomHot 报告间隔帧；未设/≤0 回落 600。 */
    public int hotPeriod() { return hotPeriod > 0 ? hotPeriod : 600; }
    public boolean metalActive() { return backend == Backend.METAL; }

    /** PomMixinPlugin.shouldApplyMixin 的决策实现。 */
    public boolean applyMixin(String mixinClassName) {
        if (!metalActive()) return false;
        if (NOAPI_MIXINS.contains(mixinClassName)) return glContext == GlContext.NOAPI;
        if (mixinClassName.startsWith("com.pixelonmetal.mixin.embeddium.")) {
            return embeddiumCompatEnabled();
        }
        return true;
    }

    /**
     * embeddium compat 组门控：pom.compat.embeddium=on/off 显式；
     * 默认 auto——类路径上有 embeddium 才注入（资源探测不触发其类初始化；
     * LoadingModList 在 mixin 期未必就绪，类路径探测最稳）。
     */
    private static volatile int embeddiumCompat = -1;

    private static boolean embeddiumCompatEnabled() {
        int v = embeddiumCompat;
        if (v >= 0) return v == 1;
        String prop = System.getProperty("pom.compat.embeddium");
        boolean on;
        if ("off".equalsIgnoreCase(prop)) {
            on = false;
        } else if ("on".equalsIgnoreCase(prop)) {
            on = true;
        } else {
            on = Thread.currentThread().getContextClassLoader()
                    .getResource("me/jellysquid/mods/sodium/client/SodiumClientMod.class") != null;
        }
        embeddiumCompat = on ? 1 : 0;
        return on;
    }
}
