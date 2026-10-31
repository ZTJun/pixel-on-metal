package com.pixelonmetal.surface;

import com.pixelonmetal.PixelOnMetal;
import com.pixelonmetal.PomConfig;
import com.pixelonmetal.backend.PomBudget;
import com.pixelonmetal.backend.PomFramebuffer;
import com.pixelonmetal.backend.PomTexture;
import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.diag.PomSelfTest;
import com.pixelonmetal.diag.PomState;
import com.pixelonmetal.facade.PomDrawEngine;
import com.pixelonmetal.facade.PomFacade;
import com.pixelonmetal.facade.PomStats;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;

import java.io.File;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;

/**
 * 帧循环接管：RenderSystem.flipFrame 内 glfwSwapBuffers 的 redirect 目标。
 * vanilla 的 BufferBuilder.clear→poll 顺序由 flipFrame 自身保留，
 * 本类只替换 swap 一步：cb→pomPresent→pomCmdCommit。
 *
 * P1c cb 生命周期：vanilla 渲染发生在两次 flipFrame 之间——cb 由
 * PomDrawEngine 懒开（首个 draw/上传需求时），flipFrame 复用本帧 cb；
 * 本帧零 draw 也在此新建（present 必须走 cb）。提交序列（§E2a）：
 * endEncoder（在飞 pass 收口）→ pomPresent(src) → pomCmdCommit → 复位。
 * present 源 = FBO0 color0（screenTex，draw 产物）；未物化回退 clearTex。
 *
 * 启动序列（首帧一次）：bridge → attach → GL 上下文断言 → selftest →
 * watermark → FIRST_FRAME；任何失败 → POM_STATE:<NAME>_FAIL + 真 swap 兜底。
 */
public final class PomPresentLoop {
    private static final PomConfig CFG = PomConfig.current();

    private static long clearTex = 0;
    private static int screenTexId = 0; // FBO0 color0 载体：TEXTURES 内部 id（负值），handle 随尺寸重建
    private static int cw = 0, ch = 0;
    private static int frame = 0;
    private static int lastVsync = -1; // -1=未采样（首帧必下发）
    private static long lastFrameNs = 0; // 帧间隔 spike 检测（0=未初始化）
    private static long lastDrawableWaitNs = 0; // dWait 分解：native 累计基线
    private static boolean startup = false;
    private static boolean allChangedFired = false;
    private static int capUntil = 0; // 按需捕获的停止帧（0=未在捕）
    private static boolean enterPrev = false; // 回车边沿检测
    private static boolean lmbPrev = false;   // 左键边沿检测（录影带触发）
    private static int filmUntil = 0;         // 录影带窗口（0=未在录）
    private static long lastCbErr = -1;

    private PomPresentLoop() {}

    /**
     * 回退 swap：noapi 模式下窗口无 GL 上下文，glfwSwapBuffers 只产生
     * GLFW_NO_WINDOW_CONTEXT 错误回调（噪音）——该模式直接返回（审计 M-5 噪音）。
     */
    private static void fallbackSwap(long glfwWindow) {
        if (CFG.glContext() != PomConfig.GlContext.NOAPI) {
            GLFW.glfwSwapBuffers(glfwWindow);
        }
    }

    public static void flipFrame(long glfwWindow) {
        com.pixelonmetal.facade.PomFacade.markRenderThread(); // T1 哨兵标定（恒渲染线程）
        if (PomSurface.layer() == 0) {
            if (!startupOnce(glfwWindow)) {
                fallbackSwap(glfwWindow);
                return;
            }
        }
        if (PomBridge.state() != PomBridge.State.READY) {
            fallbackSwap(glfwWindow);
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        // vsync 选项接线（此前 displaySync 恒 true、游戏内开关被旁路）——
        // 选项变化时下发 pomLayerSetDisplaySync；GL swapinterval(0/1) 语义对齐
        int v = mc.options.enableVsync().get() ? 0 : 1;
        if (v != lastVsync) { lastVsync = v; PomSurface.setPresentMode(v); }
        int w = Math.max(1, mc.getWindow().getWidth());
        int h = Math.max(1, mc.getWindow().getHeight());
        if (w != cw || h != ch) {
            cw = w;
            ch = h;
            // B1：presentMode 须跟随用户 vsync 偏好（字面 0 会在 resize 时
            // 静默重开 displaySync，把"关垂直同步"无声覆盖回 FIFO）。
            PomBridge.pomConfigureLayer(PomSurface.layer(), w, h, lastVsync);
            PomState.markKV("LAYER_CONFIGURED", "w=" + w + " h=" + h);
            releaseTex();
        }

        if (PomDrawEngine.queue() == 0) { fallbackSwap(glfwWindow); return; }

        if (clearTex == 0) clearTex = makeClearTex(w, h);
        if (clearTex == 0) { fallbackSwap(glfwWindow); return; }
        if (screenTexId == 0) ensureScreenTex(w, h); // P1a：FBO0 语义载体；失败置 -1 节流不阻断 present

        // P1c：cb 懒开复用（本帧 draw 已建则沿用，上传已随懒开 flush 过）；
        // 零 draw 帧在此新建——present 必须走 cb
        long cb = PomDrawEngine.ensureCommandBuffer();
        if (cb == 0) { fallbackSwap(glfwWindow); return; }
        PomDrawEngine.endEncoder(); // 在飞 pass 收口（Metal 同时至多一个 encoder）
        // I-33：帧界兜底——零 draw FBO 的挂起 clear 落成 clear-only pass，
        // 否则 vanilla「每帧清」契约破缺、辅 target 残留旧帧像素。
        PomDrawEngine.drainPendingClears();
        long src = presentSrc();
        long pr0 = com.pixelonmetal.diag.PomHot.t();
        PomBridge.pomPresent(cb, PomSurface.layer(), src, 0, presentMinDuration(mc));
        com.pixelonmetal.diag.PomHot.te("pres", pr0);
        // pres 分解：native 累计 nextDrawable 等待——增量即本帧背压睡眠量
        // （te 喂等值 ns：dWait≈pres → pres 全为等待；差距大 → 编码真活）。
        long dw = PomBridge.pomDrawableWaitNs();
        if (dw != lastDrawableWaitNs) {
            com.pixelonmetal.diag.PomHot.te("dWait",
                    System.nanoTime() - (dw - lastDrawableWaitNs));
            lastDrawableWaitNs = dw;
        }
        PomDrawEngine.commitFrame(cb);   // A1：事件信号 → commit → 计数（pom.sync 同步等）
        PomDrawEngine.onCommitted();

        frame++;
        com.pixelonmetal.facade.PomDrawEngine.frameNo = frame;
        com.pixelonmetal.facade.PomDrawEngine.flushGuiDump(frame, src);
        com.pixelonmetal.backend.PomPipelineCache.archiveOpen();       // G5：幂等
        com.pixelonmetal.backend.PomPipelineCache.archiveSaveTick(frame);
        long nowNs = System.nanoTime();
        if (lastFrameNs != 0) {
            com.pixelonmetal.facade.PomStall.frameDelta(nowNs - lastFrameNs, frame, mc.level != null);
        }
        lastFrameNs = nowNs;
        // 按需捕获：回车边沿（游戏内）或 watch pom-dump/CAPTURE_ME（脚本）——
        // 复现型渲染 bug 的现场取证通道（block-break 闪烁/水面条纹等）。
        // 默认关（I-15）：Enter 是常用键，误触=全量仪器化 ~2s 卡。--capture 显式开。
        boolean enter = CAPTURE_ENABLED && org.lwjgl.glfw.GLFW.glfwGetKey(glfwWindow,
                org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER) == org.lwjgl.glfw.GLFW.GLFW_PRESS;
        // I-15c：去掉 mc.screen 守卫——GUI 类 bug（列表错位/半透明 quad）的
        // 取证恰恰要求屏幕开着；--capture opt-in 已挡误触。
        boolean enterTrig = enter && !enterPrev;
        enterPrev = enter;
        boolean fileTrig = CAPTURE_ENABLED && frame % 30 == 0 && new File("pom-dump/CAPTURE_ME").exists()
                && new File("pom-dump/CAPTURE_ME").delete();
        // I-15e：GUIDUMP_ME → 下一帧全量 draw 诊断落盘（GUI 半透明/Y 错位取证，
        // 无 flag——touch 文件即显式意图；帧%30 轮询摊薄 stat 开销）。
        if (frame % 30 == 0 && new File("pom-dump/GUIDUMP_ME").exists()
                && new File("pom-dump/GUIDUMP_ME").delete()) {
            com.pixelonmetal.facade.PomDrawEngine.armGuiDump(frame);
            PixelOnMetal.LOGGER.info("[pixelonmetal] guidump armed frame={}", frame);
        }
        // STATSDUMP_ME → 全量计数当场落日志（exitafter 0 长跑拿不到
        // exit dump 的补齐通道；%30 轮询同族）。
        if (frame % 30 == 0 && new File("pom-dump/STATSDUMP_ME").exists()
                && new File("pom-dump/STATSDUMP_ME").delete()) {
            com.pixelonmetal.facade.PomStats.dump();
            com.pixelonmetal.diag.PomHot.dump();
        }
        // Golden PNG：-Dpom.golden=off1,off2,...（=1 用默认 0,120,1200）——
        // 世界就绪帧（level+levelRenderer 同帧就位）为基准，逐命中 dump
        // present PNG。回归语义取证：同点位重跑 diff 即得像素级回归面。
        if (GOLDEN_AT != null && mc.level != null && mc.levelRenderer != null) {
            if (worldEntryFrame < 0) {
                worldEntryFrame = frame;
                PixelOnMetal.LOGGER.info("[pixelonmetal] golden base frame={}", frame);
            }
            if (goldenIdx < GOLDEN_AT.length
                    && frame == worldEntryFrame + GOLDEN_AT[goldenIdx]) {
                new File("pom-dump").mkdirs();
                PomBridge.pomDebugDumpTex(PomDrawEngine.queue(), src,
                        String.format("pom-dump/golden-f%06d.png", frame));
                PixelOnMetal.LOGGER.info("[pixelonmetal] golden dump frame={} (+{})",
                        frame, GOLDEN_AT[goldenIdx]);
                goldenIdx++;
            }
        }
        if ((enterTrig || fileTrig) && capUntil == 0) {
            int rc = PomBridge.pomCaptureStart(PomBridge.device(),
                    "pom-dump/capture-" + frame + "-ondemand.gputrace");
            PixelOnMetal.LOGGER.info("[pixelonmetal] on-demand gputrace rc={} frame={} by={}",
                    rc, frame, enterTrig ? "enter" : "file");
            if (rc == 0) capUntil = frame + 10;   // I-15b：120→10f（够用且省仪器化开销）
        }
        // 录影带：按住左键（破坏动作）边沿 → dump 接下来 15 帧 present PNG——
        // 破坏闪烁的逐帧取证（坏帧号 ↔ gputrace 帧号对齐定位）。默认关（I-11）。
        boolean lmb = FILM_ENABLED && org.lwjgl.glfw.GLFW.glfwGetMouseButton(glfwWindow,
                org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_LEFT) == org.lwjgl.glfw.GLFW.GLFW_PRESS;
        if (lmb && !lmbPrev && mc.screen == null) filmUntil = frame + 15;
        lmbPrev = lmb;
        if (filmUntil > 0 && frame < filmUntil) {
            new File("pom-dump").mkdirs();
            PomBridge.pomDebugDumpTex(PomDrawEngine.queue(), src,
                    String.format("pom-dump/film-%06d.png", frame));
            if (frame + 1 == filmUntil) filmUntil = 0;
        }
        if (capUntil > 0 && frame >= capUntil) {
            PomBridge.pomCaptureStop();
            PixelOnMetal.LOGGER.info("[pixelonmetal] on-demand gputrace stop frame={}", frame);
            capUntil = 0;
        }
        if (GPTRACE_AT > 0 && frame == GPTRACE_AT) {   // A6：编程捕获窗口起点
            // MTLCapture 不覆盖已存在包（实测 NSError）——文件名带帧号防冲突
            int rc = PomBridge.pomCaptureStart(PomBridge.device(),
                    "pom-dump/capture-" + frame + ".gputrace");
            String emsg = rc < 0 ? " err=\"" + PomBridge.pomLastErrorMessage() + "\"" : "";
            PixelOnMetal.LOGGER.info("[pixelonmetal] gputrace capture start rc={} frame={}{}", rc, frame, emsg);
        }
        if (GPTRACE_AT > 0 && frame == GPTRACE_AT + 120) {
            PomBridge.pomCaptureStop();
            PixelOnMetal.LOGGER.info("[pixelonmetal] gputrace capture stop frame={}", frame);
        }
        if (CFG.dumpFrames() > 0 && frame % CFG.dumpFrames() == 0) {
            new File("pom-dump").mkdirs();
            PomBridge.pomDebugDumpTex(PomDrawEngine.queue(), src,
                    String.format("pom-dump/frame-%06d.png", frame));
            // P1c 诊断：drawable 直读 dump——呈现链路的 ground truth（验收后裁）
            long dtex = PomBridge.pomLastDrawableTex();
            if (dtex != 0) {
                PomBridge.pomDebugDumpTex(PomDrawEngine.queue(), dtex,
                        String.format("pom-dump/drawable-%06d.png", frame));
                PomBridge.pomRelease(dtex);
            }
        }
        long cbErr = PomBridge.state() == PomBridge.State.READY ? PomBridge.pomCbErr() : 0;
        if (cbErr != lastCbErr) {
            lastCbErr = cbErr;
            PomState.markKV("CB_ERR", "n=" + cbErr + " " + PomBridge.pomCbErrDesc());
        }
        int perr = PomBridge.pomLastError(); // pomPresent 早退码（24-29 定位失败点）——读后清槽
        if (perr != 0) PomState.markKV("PRES_ERR", "code=" + perr + " " + PomBridge.pomLastErrorMessage());
        if (frame % 300 == 0) {
            PomState.markKV("FT", com.pixelonmetal.facade.PomStall.percentiles());
            Runtime rt = Runtime.getRuntime();
            long heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576;
            PomState.markKV("HB", "frame=" + frame + " facadeCalls=" + PomStats.total()
                    + " heap=" + heapUsedMb + "M"
                    + " direct=" + (directBufBytes() / 1048576) + "M"
                    + " mtl=" + (PomBridge.pomDeviceAllocatedSize(PomBridge.device()) / 1048576) + "M"
                    + " nB{b=" + (PomBridge.pomDiagBufBytes() / 1048576)
                    + ",t=" + (PomBridge.pomDiagTexBytes() / 1048576)
                    + ",h=" + PomBridge.pomDiagHandles() + "}"
                    + " mB{t=" + (PomFacade.TEXTURES.totalBytes() / 1048576)
                    + ",g=" + (com.pixelonmetal.compat.PomGl.totalBytes() / 1048576)
                    + ",b=" + (PomFacade.BUFFERS.totalBytes() / 1048576)
                    + ",s=" + (PomFacade.UPLOADS.stagingBytes() / 1048576) + "}"
                    + " regs{t=" + PomFacade.TEXTURES.size()
                    + ",b=" + PomFacade.BUFFERS.size()
                    + ",v=" + PomFacade.VAOS.size() + "}"
                    + " ck{" + PomStats.segment("chunk.") + "}"
                    + " sk{" + PomStats.segment("drawSkip.") + "}"
                    + " cp{" + PomStats.segment("compat.") + "}"
                    + " up{r=" + PomStats.get("uploadReject")
                    + ",s=" + PomStats.get("uploadStale")
                    + ",g=" + PomStats.get("stageFail")
                    + ",f=" + PomStats.get("uploadFlush") + "}"
                    + " cbE=" + cbErr
                    + " gpu=" + String.format(java.util.Locale.ROOT, "%.2f",
                        Double.longBitsToDouble(PomBridge.pomLastGpuMs()))
                    + "/" + String.format(java.util.Locale.ROOT, "%.2f",
                        Double.longBitsToDouble(PomBridge.pomMaxGpuMs())) + "ms"
                    + " df{" + PomStats.segment("drawFbo.") + "}"
                    + " f0p=" + (PomStats.get("pass.f0.load") + PomStats.get("pass.f0.clear"))
                    + " b0=" + PomStats.get("bind0") + " bf=" + PomStats.get("bindFbo")
                    + " bl{" + PomStats.segment("blit") + "}"
                    + " lo{" + PomStats.segment("logicOp.") + "}"
                    + " ba{" + PomStats.segment("bufAlloc.") + "}");
        }
        if (CFG.allChangedAt() > 0 && !allChangedFired && frame >= CFG.allChangedAt()
                && mc.levelRenderer != null) {
            // I-5 无人值守复现钩：渲染距离 Apply 走同一 allChanged 终点；
            // ≥N 帧且世界已加载时触发一次（慢加载不误窗口）。
            allChangedFired = true;
            com.pixelonmetal.PixelOnMetal.LOGGER.warn(
                    "[pixelonmetal] POM_ALLCHANGED trigger frame={}", frame);
            mc.levelRenderer.allChanged();
        }
        if (CFG.exitAfter() > 0 && frame >= CFG.exitAfter()) {
            PomStats.dump(); // 验收侧诊断：计数全量进日志（skip 原因排查靠它）
            PomState.mark("EXIT");
            mc.stop();
        }
        // P2d：热点计数周期报告驱动（默认关≈零开销——首行 volatile 判断即返）
        com.pixelonmetal.diag.PomHot.tick(frame);
        if (!flywheelChecked && mc.level != null) {
            flywheelChecked = true;
            checkFlywheelBackend();
        }
    }

    /** A6：-Dpom.gputrace=N → 第 N 帧起捕获 120 帧到 pom-dump/capture.gputrace。 */
    private static final int GPTRACE_AT =
            Integer.getInteger("pom.gputrace", 0);

    /** 录影带取证开关（I-11）：LMB 边沿触发 15 帧 PNG dump。每帧 dump = 渲染线程
     *  同步 GPU 回读+PNG 编码（pomTexReadback waitUntilCompleted ≈60-80ms）——
     *  默认关闭：常开会让任何 LMB 事件（破坏/点按钮）引爆 ~1s 卡顿。 */
    private static final boolean FILM_ENABLED = flag("pom.film");

    /** 按需 gputrace 取证开关（I-15）：回车边沿/CAPTURE_ME 文件触发 120 帧捕获——
     *  捕获期 Metal 走全量仪器化路径，帧耗显著上升。默认关闭：Enter 在游戏里是
     *  常用确认键，常开=误触即卡 ~2s。取证时用 --capture 启动参数显式开启。 */
    private static final boolean CAPTURE_ENABLED = flag("pom.capture");

    /** Golden PNG 帧点表：-Dpom.golden=off1,off2,... 相对世界就绪帧；
     *  =1/true/空串 → 默认 0,120,1200。null=关。 */
    private static final int[] GOLDEN_AT = parseGolden(System.getProperty("pom.golden"));
    private static int worldEntryFrame = -1;
    private static int goldenIdx = 0;

    private static int[] parseGolden(String v) {
        if (v == null) return null;
        if (v.isBlank() || "1".equals(v) || "true".equalsIgnoreCase(v)
                || "on".equalsIgnoreCase(v)) v = "0,120,1200";
        String[] parts = v.split(",");
        int[] a = new int[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) a[i] = Integer.parseInt(parts[i].trim());
        } catch (NumberFormatException e) { return null; }
        java.util.Arrays.sort(a);
        return a;
    }

    /** getBoolean 只认 "true"——`pom.x=1` 静默 false（I-15d）。兼容 1/true/on。 */
    private static boolean flag(String key) {
        String v = System.getProperty(key);
        return "true".equalsIgnoreCase(v) || "1".equals(v) || "on".equalsIgnoreCase(v);
    }

    /** A7：vanilla framerateLimit → present:afterMinimumDuration: 的最小帧时长。
     *  fps∈(0,260) → 1/fps 秒；260=unlimited/0=关闭限帧 → 0（vsync 由
     *  displaySyncEnabled 承担，语义与 GL swapinterval+limiter 对齐）。 */
    private static double presentMinDuration(Minecraft mc) {
        int fps = mc.options.framerateLimit().get();
        return (fps > 0 && fps < 260) ? 1.0 / fps : 0.0;
    }

    private static boolean flywheelChecked = false;

    /** I-9 语义守卫：Forge 47 mods.toml 无 incompatible 类型，降级为运行时声明——
     *  flywheel 在场且 backend≠flywheel:off 时其 instancing 引擎走原生 GL 直调，
     *  渲染不可见且污染 facade 状态；此处一次性醒目告警。
     *  -Dpom.flwguard=off 可关；=strict 则致命（世界加载即拒）。 */
    private static void checkFlywheelBackend() {
        String mode = System.getProperty("pom.flwguard", "warn");
        if ("off".equals(mode)) return;
        // ModList 判在场（类名猜测不可靠——P2b-cert 实证 api 探测静默吞错）
        if (!net.minecraftforge.fml.ModList.get().isLoaded("flywheel")) {
            PixelOnMetal.LOGGER.info("[pixelonmetal] flywheel 未加载，I-9 守卫跳过");
            return;
        }
        String bid = "unknown";
        Boolean on = null;
        try {
            Class<?> bm = Class.forName("dev.engine_room.flywheel.api.backend.BackendManager");
            on = (Boolean) bm.getMethod("isBackendOn").invoke(null);
            try {
                bid = String.valueOf(bm.getMethod("currentBackend").invoke(null));
            } catch (Throwable ignored) { /* 标签拿不到就用 bool 结论 */ }
        } catch (Throwable t) {
            // 在场但查不到激活态——按保守激活处理（宁多报不漏报）
            PixelOnMetal.LOGGER.warn("[pixelonmetal] flywheel backend 查询失败，按激活处理: {}", t.toString());
            on = Boolean.TRUE;
        }
        if (Boolean.FALSE.equals(on)) {
            PixelOnMetal.LOGGER.info(
                    "[pixelonmetal] flywheel backend=off（I-9 缓解生效，visualization 回落 vanilla）");
            return;
        }
        String msg = "[pixelonmetal] !! FLYWHEEL BACKEND ACTIVE (" + bid + ") —— "
                + "Flywheel 渲染面走原生 GL 直调绕过 Metal，contraption/kinetics 将不可见！"
                + "请在 config/flywheel-client.toml 设 backend = \"flywheel:off\""
                + "（I-9 缓解）或等待 facade-engine 后端（I-9 正路）。";
        if ("strict".equals(mode)) {
            throw new IllegalStateException(msg);
        }
        PixelOnMetal.LOGGER.error("{}", msg);
    }

    /** 堆外内存探针（D33）：direct+mapped BufferPool 总量——
     *  off-heap 是 ps rss 低报盲区，HB 必须显式带出。 */
    private static long directBufBytes() {
        long total = 0;
        for (BufferPoolMXBean p : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            total += p.getMemoryUsed();
        }
        return total;
    }

    /**
     * present 源解析：FBO0 color0（screenTex，draw 产物的真正宿主）优先；
     * 未物化/已释放回退 clearTex（P0 路径——attach 失败兜底画面语义保留）。
     */
    private static long presentSrc() {
        PomFramebuffer fbo0 = PomFacade.FBOS.lookup(0);
        if (fbo0 != null && fbo0.colorTex(0) != 0) {
            PomTexture t = PomFacade.TEXTURES.get((int) fbo0.colorTex(0));
            if (t != null && t.handle() != 0 && !t.released()) return t.handle();
        }
        return clearTex;
    }

    /** jar 内嵌 pom-build.properties → "sha=xxx[-dirty]"，缺席=dev 环境。 */
    private static String buildStamp() {
        try (java.io.InputStream in = PomPresentLoop.class.getResourceAsStream("/pom-build.properties")) {
            if (in == null) return "dev";
            java.util.Properties p = new java.util.Properties();
            p.load(in);
            return "sha=" + p.getProperty("sha", "?");
        } catch (Throwable t) {
            return "?";
        }
    }

    /** @return true = layer 就绪可 present；false = 本帧走真 swap 兜底。 */
    private static boolean startupOnce(long glfwWindow) {
        if (startup) return false;
        startup = true;
        // 顺序即语义：bridge → GL 上下文断言 → attach ——
        // NO_GL_CONTEXT 是窗口属性，attach 失败时也必须先标记（阴性对照判据）
        PomBridge.init();
        PomState.markKV("POM_BUILD", buildStamp());
        if (CFG.glContext() == PomConfig.GlContext.NOAPI) {
            // 决定性断言：无 GL 上下文 → 屏幕上任何内容必然来自 Metal present
            PomState.mark(GLFW.glfwGetCurrentContext() == 0
                    ? "NO_GL_CONTEXT" : "GL_CTX_PRESENT");
        } else {
            PomState.markKV("GL_CONTEXT", "mode=keep");
        }
        int mode = CFG.glContext() == PomConfig.GlContext.NOAPI ? 0 : 1;
        if (CFG.attachFail() || !PomSurface.attach(glfwWindow, mode)) {
            PomState.mark("ATTACH_FAIL");
            return false;
        }
        if (CFG.selftest()) PomSelfTest.runOnce();
        PomSelfTest.runLogicOp(); // I-17 逻辑运算链探针（一次性 <5ms，LOGICOP_SELFTEST_* 落 markKV）
        if (CFG.watermark()) PomBridge.pomSetWatermark(1);
        PomState.mark("FIRST_FRAME");
        return true;
    }

    /**
     * FBO0 语义接线（R5）：drawFbo==0 ⇒ 常驻 screenTex——本步仅建立记录载体：
     * 内部 id（负值）+ PomFramebuffer(0).color[0] 回填；fmt=70(rgba8Unorm，FBO color 约定)。
     * present 源仍走 clearTex（draw 下发与 screenTex 作为真正 present src 留 P1c）。
     */
    private static void ensureScreenTex(int w, int h) {
        long tex = PomBudget.allow((long) w * h * 4) ? PomBridge.pomTexCreate(PomBridge.device(), 70, w, h, 1, 1, 5, 1) : 0;
        if (tex == 0) { screenTexId = -1; return; }  // 失败置哨兵，防每帧重试抖动
        screenTexId = PomFacade.TEXTURES.allocate(tex, w, h, 70, 1);
        PomFramebuffer fbo0 = PomFacade.FBOS.lookup(0);
        if (fbo0 != null) {
            fbo0.setColor(0, screenTexId);
            fbo0.setSize(w, h);
        }
        PomState.markKV("SCREENTEX", "id=" + screenTexId + " w=" + w + " h=" + h);
    }

    private static long makeClearTex(int w, int h) {
        // fmt=80(bgra8Unorm), usage=5(shaderRead|renderTarget)
        long tex = PomBudget.allow((long) w * h * 4) ? PomBridge.pomTexCreate(PomBridge.device(), 80, w, h, 1, 1, 5, 0) : 0;
        if (tex == 0) return 0;
        int bgra = (255 << 24) | (89 << 16) | (0 << 8) | 51;
        long buf = PomBudget.allow((long) w * h * 4) ? PomBridge.pomBufCreate(PomBridge.device(), (long) w * h * 4, 0) : 0;
        if (buf == 0) return tex;
        long ptr = PomBridge.pomBufContents(buf);
        if (ptr != 0) {
            for (long i = 0; i < (long) w * h; i++) {
                org.lwjgl.system.MemoryUtil.memPutInt(ptr + i * 4, bgra);
            }
            PomBridge.pomTexUploadRegion(tex, 0, 0, 0, w, h, ptr, w * 4);
        }
        PomDrawEngine.deferRelease(buf); // 上传可能已编码进在飞 cb（I-10）
        return tex;
    }

    private static void releaseTex() {
        if (clearTex != 0) {
            PomDrawEngine.deferRelease(clearTex); // 在飞 present 的兜底 src（I-10）
            clearTex = 0;
        }
        if (screenTexId != 0) {
            PomFacade.TEXTURES.release(screenTexId); // 记录+handle 一并释放
            screenTexId = 0;
            PomFramebuffer fbo0 = PomFacade.FBOS.lookup(0);
            if (fbo0 != null) fbo0.setColor(0, 0);
        }
    }
}
