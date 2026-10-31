package com.pixelonmetal.facade;

import com.pixelonmetal.PomConfig;
import com.pixelonmetal.backend.PomBudget;
import com.pixelonmetal.backend.PomBuffer;
import com.pixelonmetal.backend.PomFramebuffer;
import com.pixelonmetal.backend.PomMtl;
import com.pixelonmetal.backend.PomPipelineCache;
import com.pixelonmetal.backend.PomTexture;
import com.pixelonmetal.backend.PomVertexArray;
import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.diag.PomHot;
import com.pixelonmetal.diag.PomState;
import com.pixelonmetal.shader.PomPrograms;

/**
 * draw 路径编排（P1c，SPI_MAP §E2a 契约实现）：
 *
 * 时序模型——vanilla 渲染发生在两次 flipFrame 之间，故 cb 懒开：
 *   首个 draw/上传需求 → ensureCommandBuffer()（pomCmdBegin + 挂起上传 flush）；
 *   首个 draw → ensureEncoder()（按当前 drawFbo 附件表物化 passDesc，
 *   loadAction=挂起 clear ? clear : load）；后续 draw 复用同一 enc；
 *   drawFbo 切换 / _clear 中途 / 挂起 blit → encEnd + 下一 draw 重开 pass；
 *   flipFrame：endEncoder → pomPresent → pomCmdCommit → onCommitted。
 *
 * Metal 硬约束「同时至多一个活跃 encoder」由本类独占担保：
 * 所有 blit/新 pass 前先 endEncoder()。
 *
 * 拒绝语义：桥未 READY / 资源未物化 / 未知 mode / BYTE index → 计数跳过，不 crash；
 * TRIANGLE_FAN(mode=6) 无 MTL 对应拓扑——Java 侧展开为三角索引下发（§C#2，
 * expandFan：读源索引序列 v[] → (v0,v[k+1],v[k+2])，写本帧 scratch arena）。
 * 首个 DRAW_FIRST 与各类 skip 走 PomState/PomStats 供验收 grep。
 */
public final class PomDrawEngine {
    private PomDrawEngine() {}

    // ---- 帧资源 ----
    private static long queue = 0;
    private static long cb = 0;
    /** 当前 enc 服务的 drawFbo（-1 = enc 未开）。 */
    private static int passFbo = -1;
    /** FBO 附件表被改且正是当前 pass 目标 → draw 时重开。 */
    private static boolean fboDirty = false;

    // ---- per-enc 状态下发短路（enc 重开后状态全失效，靠 sent* 复位强制重发）----
    private static long sentPipeline = -1, sentDss = -1;
    private static int sentCull = -1, sentWinding = -1;
    private static int sentVpX = -1, sentVpY = -1, sentVpW = -1, sentVpH = -1;
    private static int sentScX = -1, sentScY = -1, sentScW = -1, sentScH = -1;
    /** 顶点缓冲句柄/尺寸 scratch（渲染线程独占；上限对齐 MAX_ATTRIBS 绑点组）。 */
    private static final long[] VTX_H = new long[PomVertexArray.MAX_ATTRIBS + 1];
    private static final long[] VTX_S = new long[PomVertexArray.MAX_ATTRIBS + 1];
    private static boolean sentDepthBias = false;
    private static boolean sentBlendColor = false;
    // C2：sentTex 键升维为 PomTexture 记录引用——handle 是 ObjC 裸指针，
    // 对象释放后地址可被下个纹理复用（ABA）；记录引用按分配唯一天然免疫。
    private static final PomTexture[] sentTex = new PomTexture[PomFacade.MAX_TEX_UNITS];
    private static final long[] sentSmp = new long[PomFacade.MAX_TEX_UNITS];
    // ---- L2v2② 批外围穿越去重（merge 后每批只剩 1 draw，绑定穿越成单批主成本）----
    // sentVbo/sentVboOff：vertex buffer 绑定影子——一切 pomRpeSetVertexBuffer
    // 必须经 setVbo() 助手下发，漏一条直调即影子失调（错绑渲染且 cbE 抓不到）。
    private static final long[] sentVbo = new long[32];
    private static final long[] sentVboOff = new long[32];
    // sentTexId/sentTexGen：单位级 (texId, TEX_PARAMS_GEN) 全同即跳过
    // resolveTex+samplerFor——后者每单元每批建 SmpKey 分配是最大 churn 面。
    private static final int[] sentTexId = new int[PomFacade.MAX_TEX_UNITS];
    private static final long[] sentTexGen = new long[PomFacade.MAX_TEX_UNITS];
    // sentUboOwner/sentUboGen：enc buffer(1) 的最后写入者——(prog 对象,
    // UNIFORM_GEN) 双键全同即跳过 flushUbo 整段（含重打包+2 JNI setBytes）。
    // buffer(1) 是 chunk 专属 ABI（facade UBO 在 29），无第三方写入者。
    private static Object sentUboOwner = null;
    private static long sentUboGen = -1;

    // ---- P2/A1 完成追踪（D27）：MTLSharedEvent 单调帧值。在飞深度上限 3
    // （committed - signaled ≤ 3 → RING=4 槽位覆写时其上次使用 cb 必已完成，
    // 假设从推算升级为实测）。event 创建失败降级为不节流（等价现状）。 ----
    private static long inflightEvt = 0;
    private static long committed = 0;   // 已提交 cb 序号（亦为本帧信号值）
    private static final int MAX_INFLIGHT = 3;

    /** 当前在编码 cb 将信号的序号（committed+1——帧内恒等）。 */
    public static long commitSeqNext() { return committed + 1; }
    /** 已落地完成的最大 cb 序号（无事件柄=无在飞=视为全落地）。 */
    public static long completedSeq() {
        return inflightEvt != 0 ? PomBridge.pomEventValue(inflightEvt)
                : Long.MAX_VALUE;
    }

    /** 本帧 commit 将写入的信号值（fence 语义：此刻创建者于该值置位时完成）。 */
    public static long nextSignalSeq() { return committed + 1; }
    /** A1 事件句柄（0=未物化/桥未就绪——fence 走恒完成降级）。 */
    public static long inflightEvent() { return inflightEvt; }

    // ---- I-10 延迟释放环：句柄=裸 ObjC 指针（pomObj=takeUnretainedValue，
    // 无注册表校验）。pending 队列捕获的柄若在 flush 编码前被 pomRelease →
    // dealloc→地址被新对象复用→pomObj 解析出假对象→driver 读 +0x68 SEGV
    // （I-9 崩溃实测：copyBufferToBuffer si_addr=0x68）。已编码进 cb 的引用由
    // retainedReferences 保护，未编码的 pending 柄不在其内——故一切可能被
    // pending/在飞引用的释放挂本环：4 桶按 commit 轮换，挂入到释放跨 4 commit
    // > MAX_INFLIGHT=3，复用 staging retired 同款窗口论证。 ----
    private static final java.util.List<Long>[] retired = new java.util.List[4];
    private static int retireSlot;
    static { for (int i = 0; i < retired.length; i++) retired[i] = new java.util.ArrayList<>(); }

    /** 延迟 native 释放：挂入当前桶，4 次 commit 后该桶轮换到才真 pomRelease。 */
    public static void deferRelease(long h) {
        if (h == 0) return;
        synchronized (retired) { retired[retireSlot].add(h); }
    }

    // ---- I-15e GUI 取证：pom-dump/GUIDUMP_ME 文件触发（PresentLoop 轮询，
    // 无需 flag——touch 文件本身即显式意图）→ 下一帧全量 draw 的
    // blend/深度/attribs/索引/顶点色字节落盘 guidump-<frame>.log。
    // 直接读 shared-storage buf contents（pomBufContents + memByteBuffer）——
    // 与 expandFan/UBO 同款的 CPU 直读路径，无回读同步开销。 ----
    public static volatile long frameNo = 0;
    private static volatile long dumpFrame = -1;
    private static java.io.Writer dumpW = null;
    private static int dumpLines = 0;
    // I-26：-Dpom.guidumptex 时把 guidump 帧内绑定的每个唯一纹理落盘 PNG
    // （td= 只证尺寸，texdump 证内容——toast 半透明定案用）。默认关。
    private static final boolean DUMP_TEX =
            "1".equals(System.getProperty("pom.guidumptex"))
                    || "true".equalsIgnoreCase(System.getProperty("pom.guidumptex"));
    private static final java.util.Set<Long> dumpTexSeen = new java.util.HashSet<>();
    // I-28 annotation 取证：每 draw 唯一 id + 顶点×MVP 屏幕像素 bbox + 调用栈，
    // 帧末把当帧像素落 base PNG 后 worker 线程 Java2D 叠绘色框/#id →
    // annotated-<frame>.png。id↔guidump 行↔stk 三向对照，定位不再猜。
    private static int dumpDrawId = 0;
    /** [id, x0, y0, x1, y1, rgb] —— id 框叠绘批；fb 像素坐标（image 顶向下）。 */
    private static final java.util.List<long[]> dumpAnnot = new java.util.ArrayList<>();
    private static final float[] MVP = new float[16];

    /** PresentLoop 触发：下一帧开 dump。 */
    public static void armGuiDump(long frame) {
        if (dumpFrame < 0) dumpFrame = frame + 1;
    }

    /** PresentLoop 帧末调用：越过 dump 帧即收口写盘 + 叠绘 annotation。 */
    public static void flushGuiDump(long frame, long src) {
        if (dumpFrame >= 0 && frame > dumpFrame) {
            if (dumpW != null) {
                try { dumpW.close(); } catch (java.io.IOException ignored) {}
                dumpW = null;
            }
            long df = dumpFrame;
            dumpFrame = -1;
            // I-28：当帧像素 → base PNG → worker 叠绘 id 框（渲染线程只做回读）
            if (src != 0 && !dumpAnnot.isEmpty()) {
                new java.io.File("pom-dump").mkdirs();
                String base = "pom-dump/annot-base-" + df + ".png";
                if (PomBridge.pomDebugDumpTex(queue(), src, base) == 0) {
                    final java.util.List<long[]> ann =
                            new java.util.ArrayList<>(dumpAnnot);
                    Thread t = new Thread(() -> annotate(base, df, ann), "pom-annot");
                    t.setDaemon(true);
                    t.start();
                }
            }
        }
    }

    private static void guiDump(int mode, int count, int idxType, long offset,
                                com.pixelonmetal.shader.PomProgram prog,
                                PomVertexArray.Desc desc, long ib, long ibSize,
                                long[] vtxBuf, long[] vtxSz, int nbuf,
                                int fbw, int fbh) {
        try {
            if (dumpW == null) {
                new java.io.File("pom-dump").mkdirs();
                dumpW = new java.io.BufferedWriter(new java.io.FileWriter(
                        "pom-dump/guidump-" + frameNo + ".log"));
                dumpLines = 0;
                dumpTexSeen.clear();
                dumpDrawId = 0;
                dumpAnnot.clear();
                Object scr = net.minecraft.client.Minecraft.getInstance().screen;
                dumpW.write("dump frame=" + frameNo
                        + " scr=" + (scr == null ? "-" : scr.getClass().getName()) + "\n");
            }
            if (dumpLines > 80000) return; // 世界内+GUI 同帧 ~9000 draw×多行——toast/HUD 帧末尾最易被截
            dumpLines++;
            StringBuilder sb = new StringBuilder(320);
            int drawId = dumpDrawId++;
            sb.append("draw id=").append(drawId)
                    .append(" prog=").append(prog.name()).append('/')
                    .append(PomFacade.currentProgram)
                    .append(" mode=").append(mode).append(" n=").append(count)
                    .append(" fbo=").append(PomFacade.drawFbo)
                    .append(" fb=").append(fbw).append('x').append(fbh)
                    .append(" blend=").append(PomFacade.blendEnabled ? 1 : 0)
                    .append(" src=").append(Integer.toHexString(PomFacade.srcRGBFactor))
                    .append(" dst=").append(Integer.toHexString(PomFacade.dstRGBFactor))
                    .append(" srcA=").append(Integer.toHexString(PomFacade.srcAlphaFactor))
                    .append(" dstA=").append(Integer.toHexString(PomFacade.dstAlphaFactor))
                    .append(" eq=").append(PomFacade.blendEquation)
                    .append(" mask=").append(PomFacade.maskR ? 1 : 0)
                    .append(PomFacade.maskG ? 1 : 0).append(PomFacade.maskB ? 1 : 0)
                    .append(PomFacade.maskA ? 1 : 0)
                    .append(" depth=").append(PomFacade.depthTestEnabled ? 1 : 0)
                    .append('/').append(Integer.toHexString(PomFacade.depthFunc))
                    .append('/').append(PomFacade.depthMask ? 1 : 0)
                    .append(" sc=").append(PomFacade.scissorEnabled ? 1 : 0)
                    .append(':').append(PomFacade.scissor[0]).append(',')
                    .append(PomFacade.scissor[1]).append(',')
                    .append(PomFacade.scissor[2]).append(',')
                    .append(PomFacade.scissor[3])
                    .append(" vp=").append(PomFacade.viewport[0]).append(',')
                    .append(PomFacade.viewport[1]).append(',')
                    .append(PomFacade.viewport[2]).append(',')
                    .append(PomFacade.viewport[3])
                    .append(" t=").append(PomFacade.boundTex[0])
                    .append(',').append(PomFacade.boundTex[1]);
            // td=绑定纹理实际尺寸（绑错纹理取证：id→resolveTex→w×h）
            for (int u = 0; u < 2; u++) {
                PomTexture bt = PomFacade.boundTex[u] != 0
                        ? PomFacade.resolveTex(PomFacade.boundTex[u]) : null;
                sb.append(" td").append(u).append('=').append(bt == null ? "-"
                        : bt.width() + "x" + bt.height());
                // tf=sampler 影子（min<<8|mip 打包,mag,effLodMin,effLodMax——
                // 未初始化 mip 取证：vanilla 单级纹理应为 0/0/0/0；
                // 影子失守则见默认 9986 打包 2/1/0/1000）
                PomFacade.TexParams tp = PomFacade.boundTex[u] != 0
                        ? PomFacade.texParams(PomFacade.boundTex[u]) : null;
                sb.append(" tf").append(u).append('=').append(tp == null ? "-"
                        : tp.min + "/" + tp.mag + "/"
                        + Math.max(tp.baseLevel, tp.minLod) + "/"
                        + Math.min(tp.maxLevel, tp.maxLod));
                if (DUMP_TEX && bt != null && dumpTexSeen.add(bt.handle())) {
                    new java.io.File("pom-dump").mkdirs();
                    PomBridge.pomDebugDumpTex(queue(), bt.handle(), "pom-dump/texdump-"
                            + PomFacade.boundTex[u] + '-' + bt.width() + 'x' + bt.height() + ".png");
                }
            }
            sb.append(" lop=").append(PomFacade.logicOpEnabled
                            ? Integer.toHexString(PomFacade.logicOp) : "0");
            // 矩阵关键元素（std140 列主序：diag m00/m11/m22 + 平移列 c3）——GUI 越界/偏移定位用
            if (prog.shadow() != null && prog.layout() != null) {
                java.nio.ByteBuffer ub = prog.shadow().buffer();
                for (String mn : new String[]{"ProjMat", "ModelViewMat"}) {
                    com.pixelonmetal.shader.PomUboLayout.Field f = prog.layout().field(mn);
                    if (f == null || f.offset + 60 > ub.capacity()) continue;
                    sb.append(' ').append(mn.equals("ProjMat") ? "pj" : "mv")
                            .append('{').append(ub.getFloat(f.offset))
                            .append(',').append(ub.getFloat(f.offset + 20))
                            .append(',').append(ub.getFloat(f.offset + 40))
                            .append('|').append(ub.getFloat(f.offset + 48))
                            .append(',').append(ub.getFloat(f.offset + 52))
                            .append(',').append(ub.getFloat(f.offset + 56))
                            .append(',').append(ub.getFloat(f.offset + 60)).append('}');
                }
                // cm=ColorModulator 当前值（toast 半透明等 alpha 取证）
                com.pixelonmetal.shader.PomUboLayout.Field cf = prog.layout().field("ColorModulator");
                if (cf != null && cf.offset + 16 <= ub.capacity()) {
                    sb.append(" cm{").append(ub.getFloat(cf.offset))
                            .append(',').append(ub.getFloat(cf.offset + 4))
                            .append(',').append(ub.getFloat(cf.offset + 8))
                            .append(',').append(ub.getFloat(cf.offset + 12)).append('}');
                }
            }
            sb.append('\n');
            sb.append("  attrs");
            for (int i = 0; i < PomVertexArray.MAX_ATTRIBS; i++) {
                int fmt = desc.attribs[i * 3];
                if (fmt == 0) continue;
                sb.append(' ').append(i).append(":f").append(fmt)
                        .append('@').append(desc.attribs[i * 3 + 1])
                        .append('b').append(desc.attribs[i * 3 + 2]);
            }
            sb.append(" loy");
            for (int g = 0; g < nbuf; g++) {
                sb.append(' ').append(g).append(":s").append(desc.layouts[g * 3 + 1]);
            }
            sb.append('\n');
            // 索引序列（前 6 个）→ 顶点号
            int esz = idxType == PomMtl.IDX_U16 ? 2 : 4;
            int show = Math.min(count, 6);
            int[] vi = new int[show];
            long ip = PomBridge.pomBufContents(ib);
            sb.append("  idx");
            if (ip != 0) {
                java.nio.ByteBuffer ibb = org.lwjgl.system.MemoryUtil
                        .memByteBuffer(ip, (int) Math.min(ibSize, 1 << 24))
                        .order(java.nio.ByteOrder.nativeOrder());
                for (int k = 0; k < show; k++) {
                    long p = offset + (long) k * esz;
                    vi[k] = esz == 2 ? ibb.getShort((int) p) & 0xffff
                            : ibb.getInt((int) p);
                    sb.append(' ').append(vi[k]);
                }
            }
            sb.append('\n');
            // 首个顶点的每个 enabled attrib 原始 16B（颜色即在其中）
            if (show > 0 && ip != 0) {
                int v0 = vi[0];
                for (int i = 0; i < PomVertexArray.MAX_ATTRIBS; i++) {
                    int fmt = desc.attribs[i * 3];
                    if (fmt == 0) continue;
                    int bi = desc.attribs[i * 3 + 2];
                    long stride = desc.layouts[bi * 3 + 1];
                    if (stride <= 0) stride = 16;
                    long aoff = desc.attribs[i * 3 + 1];
                    long va = v0 * stride + aoff;
                    if (va < 0 || va + 16 > vtxSz[bi]) continue;
                    long vp = PomBridge.pomBufContents(vtxBuf[bi]);
                    if (vp == 0) continue;
                    java.nio.ByteBuffer vb = org.lwjgl.system.MemoryUtil
                            .memByteBuffer(vp + va, 16)
                            .order(java.nio.ByteOrder.nativeOrder());
                    sb.append("  v0.a").append(i).append(' ');
                    for (int b = 0; b < 16; b++) {
                        sb.append(String.format("%02x", vb.get(b) & 0xff));
                    }
                    sb.append("  f=").append(vb.getFloat(0));
                    sb.append(',').append(vb.getFloat(4));
                    sb.append(',').append(vb.getFloat(8)).append('\n');
                }
            }
            // I-28 rect= 顶点×MVP 屏幕像素 bbox + annot 收集（image 顶向下坐标系）
            long[] rct = drawBounds(prog, desc, ib, ibSize, vtxBuf, vtxSz,
                    mode, count, idxType, offset, fbw, fbh);
            // I-26 取证：首个 FLOAT2 attr 的 uv bbox（纹理采样区域直证）
            float[] uv = uvRange(desc, ib, ibSize, vtxBuf, vtxSz,
                    count, idxType, offset);
            if (uv != null) {
                sb.append("  uv=").append(uv[0]).append(',').append(uv[1])
                        .append(',').append(uv[2]).append(',').append(uv[3]).append('\n');
            }
            if (rct != null) {
                int rgb = java.awt.Color.HSBtoRGB(
                        (prog.name().hashCode() & 0xffff) / 65535f, 0.75f, 1f) & 0xffffff;
                rct[0] = drawId;
                rct[5] = rgb;
                dumpAnnot.add(rct);
                sb.append("  rect=").append(rct[1]).append(',').append(rct[2])
                        .append(',').append(rct[3]).append(',').append(rct[4]).append('\n');
            }
            sb.append("  stk{").append(callerStack()).append("}\n");
            dumpW.write(sb.toString());
        } catch (java.io.IOException ignored) {}
    }

    /** I-28：过滤 pom/java/lwjgl 帧后的前 4 级真实调用者（SRG 方法名直出）。 */
    private static String callerStack() {
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        StringBuilder sb = new StringBuilder(160);
        int kept = 0;
        for (StackTraceElement e : st) {
            String cn = e.getClassName();
            if (cn.startsWith("java.") || cn.startsWith("jdk.") || cn.startsWith("sun.")
                    || cn.startsWith("com.pixelonmetal.") || cn.startsWith("org.lwjgl.")) {
                continue;
            }
            if (kept > 0) sb.append("<-");
            sb.append(cn, cn.lastIndexOf('.') + 1, cn.length())
                    .append('.').append(e.getMethodName());
            if (++kept >= 4) break;
        }
        return sb.toString();
    }

    /**
     * I-28：索引序列→顶点 pos(attrib0)×(proj·mv)→NDC→viewport→image 像素 bbox。
     * 返回 {id 占位, x0, y0, x1, y1, rgb 占位}；无有效点/矩阵缺失 → null。
     * image 坐标 = fbh - GL_y（GL 布局存储→image 顶向下）。
     */
    private static long[] drawBounds(com.pixelonmetal.shader.PomProgram prog,
                                     PomVertexArray.Desc desc, long ib, long ibSize,
                                     long[] vtxBuf, long[] vtxSz, int mode, int count,
                                     int idxType, long offset, int fbw, int fbh) {
        if (prog.shadow() == null || prog.layout() == null || count <= 0) return null;
        java.nio.ByteBuffer ub = prog.shadow().buffer();
        com.pixelonmetal.shader.PomUboLayout.Field pf = prog.layout().field("ProjMat");
        com.pixelonmetal.shader.PomUboLayout.Field mf = prog.layout().field("ModelViewMat");
        if (pf == null || mf == null || pf.offset + 64 > ub.capacity()
                || mf.offset + 64 > ub.capacity()) return null;
        // MVP = P·M（std140 col-major float[16]）
        for (int c = 0; c < 4; c++) {
            for (int r = 0; r < 4; r++) {
                float s = 0;
                for (int k = 0; k < 4; k++) {
                    s += ub.getFloat(pf.offset + (k * 4 + r) * 4)
                            * ub.getFloat(mf.offset + (c * 4 + k) * 4);
                }
                MVP[c * 4 + r] = s;
            }
        }
        int esz = idxType == PomMtl.IDX_U16 ? 2 : 4;
        long ip = PomBridge.pomBufContents(ib);
        if (ip == 0) return null;
        java.nio.ByteBuffer ibb = org.lwjgl.system.MemoryUtil
                .memByteBuffer(ip, (int) Math.min(ibSize, 1 << 24))
                .order(java.nio.ByteOrder.nativeOrder());
        int pfmt = desc.attribs[0];
        if (pfmt == 0) return null;
        int bi = desc.attribs[2];
        long aoff = desc.attribs[1];
        long stride = desc.layouts[bi * 3 + 1];
        if (stride <= 0) stride = 12;
        long vp0 = PomBridge.pomBufContents(vtxBuf[bi]);
        if (vp0 == 0) return null;
        java.nio.ByteBuffer vb = org.lwjgl.system.MemoryUtil
                .memByteBuffer(vp0, (int) Math.min(vtxSz[bi], 1 << 26))
                .order(java.nio.ByteOrder.nativeOrder());
        int n = Math.min(count, 1 << 16);
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
        int vpx = PomFacade.viewport[0], vpy = PomFacade.viewport[1];
        int vpw = PomFacade.viewport[2], vph = PomFacade.viewport[3];
        for (int k = 0; k < n; k++) {
            long p = offset + (long) k * esz;
            if (p + esz > ibb.capacity()) break;
            int vi = esz == 2 ? ibb.getShort((int) p) & 0xffff : ibb.getInt((int) p);
            long va = (long) vi * stride + aoff;
            if (va < 0 || va + 12 > vb.capacity()) continue;
            float x = vb.getFloat((int) va), y = vb.getFloat((int) va + 4),
                    z = vb.getFloat((int) va + 8);
            float cx = MVP[0] * x + MVP[4] * y + MVP[8] * z + MVP[12];
            float cy = MVP[1] * x + MVP[5] * y + MVP[9] * z + MVP[13];
            float cw = MVP[3] * x + MVP[7] * y + MVP[11] * z + MVP[15];
            if (Math.abs(cw) < 1e-6f) continue;
            float sx = vpx + (cx / cw * 0.5f + 0.5f) * vpw;
            float sy = fbh - (vpy + (cy / cw * 0.5f + 0.5f) * vph); // GL→image 顶向下
            if (sx < x0) x0 = sx; if (sx > x1) x1 = sx;
            if (sy < y0) y0 = sy; if (sy > y1) y1 = sy;
        }
        if (x1 < x0 || y1 < y0) return null;
        long ix0 = Math.max(0, (long) Math.floor(x0));
        long iy0 = Math.max(0, (long) Math.floor(y0));
        long ix1 = Math.min(fbw, (long) Math.ceil(x1));
        long iy1 = Math.min(fbh, (long) Math.ceil(y1));
        return new long[]{-1, ix0, iy0, ix1, iy1, 0};
    }

    /**
     * I-26 取证：首个 FLOAT2(VTX_FLOAT2) attr 跨全部索引顶点的 (u0,v0,u1,v1) bbox。
     * 返回 null=无 float2 attr/缓冲不可读。仅 dump 路径调用。
     */
    private static float[] uvRange(PomVertexArray.Desc desc, long ib, long ibSize,
                                   long[] vtxBuf, long[] vtxSz, int count,
                                   int idxType, long offset) {
        int attr = -1;
        for (int i = 0; i < PomVertexArray.MAX_ATTRIBS; i++) {
            if (desc.attribs[i * 3] == PomMtl.VTX_FLOAT2) { attr = i; break; }
        }
        if (attr < 0) return null;
        int bi = desc.attribs[attr * 3 + 2];
        long aoff = desc.attribs[attr * 3 + 1];
        long stride = desc.layouts[bi * 3 + 1];
        if (stride <= 0) stride = 8;
        long ip = PomBridge.pomBufContents(ib);
        long vp0 = PomBridge.pomBufContents(vtxBuf[bi]);
        if (ip == 0 || vp0 == 0) return null;
        java.nio.ByteBuffer ibb = org.lwjgl.system.MemoryUtil
                .memByteBuffer(ip, (int) Math.min(ibSize, 1 << 24))
                .order(java.nio.ByteOrder.nativeOrder());
        java.nio.ByteBuffer vb = org.lwjgl.system.MemoryUtil
                .memByteBuffer(vp0, (int) Math.min(vtxSz[bi], 1 << 26))
                .order(java.nio.ByteOrder.nativeOrder());
        int esz = idxType == PomMtl.IDX_U16 ? 2 : 4;
        int n = Math.min(count, 1 << 16);
        float u0 = Float.MAX_VALUE, v0 = Float.MAX_VALUE;
        float u1 = -Float.MAX_VALUE, v1 = -Float.MAX_VALUE;
        for (int k = 0; k < n; k++) {
            long p = offset + (long) k * esz;
            if (p + esz > ibb.capacity()) break;
            int vi = esz == 2 ? ibb.getShort((int) p) & 0xffff : ibb.getInt((int) p);
            long va = (long) vi * stride + aoff;
            if (va < 0 || va + 8 > vb.capacity()) continue;
            float u = vb.getFloat((int) va), v = vb.getFloat((int) va + 4);
            if (u < u0) u0 = u; if (u > u1) u1 = u;
            if (v < v0) v0 = v; if (v > v1) v1 = v;
        }
        return u1 >= u0 && v1 >= v0 ? new float[]{u0, v0, u1, v1} : null;
    }

    /** I-28：worker 线程——base PNG 上叠绘 id 框 → annotated-<frame>.png。 */
    private static void annotate(String basePath, long dumpFr, java.util.List<long[]> ann) {
        try {
            java.awt.image.BufferedImage src =
                    javax.imageio.ImageIO.read(new java.io.File(basePath));
            if (src == null) return;
            // base 是 GL 布局存储序（行0=屏幕底）——翻转到屏幕方向后再叠绘
            // （rect 坐标本就是屏幕顶向下系）。
            int w = src.getWidth(), h = src.getHeight();
            java.awt.image.BufferedImage im =
                    new java.awt.image.BufferedImage(w, h, src.getType());
            java.awt.Graphics2D gf = im.createGraphics();
            gf.drawImage(src, 0, 0, w, h, 0, h, w, 0, null);
            gf.dispose();
            java.awt.Graphics2D g = im.createGraphics();
            g.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.BOLD, 15));
            for (long[] a : ann) {
                int id = (int) a[0], rgb = (int) a[5];
                int x0 = (int) a[1], y0 = (int) a[2], x1 = (int) a[3], y1 = (int) a[4];
                g.setColor(new java.awt.Color(rgb));
                g.drawRect(x0, y0, Math.max(2, x1 - x0), Math.max(2, y1 - y0));
                String tag = "#" + id;
                int ty = y0 > 18 ? y0 - 2 : y0 + Math.max(14, y1 - y0 - 2);
                g.setColor(java.awt.Color.BLACK);
                g.drawString(tag, x0 + 1, ty + 1);
                g.setColor(new java.awt.Color(rgb));
                g.drawString(tag, x0, ty);
            }
            g.dispose();
            javax.imageio.ImageIO.write(im, "png",
                    new java.io.File("pom-dump/annotated-" + dumpFr + ".png"));
            com.pixelonmetal.PixelOnMetal.LOGGER.info(
                    "[pixelonmetal] annotated guidump frame={} draws={}", dumpFr, ann.size());
        } catch (Throwable t) {
            com.pixelonmetal.PixelOnMetal.LOGGER.warn(
                    "[pixelonmetal] annotate failed: {}", t.toString());
        }
    }

    public static long queue() {
        if (queue == 0 && PomBridge.state() == PomBridge.State.READY) {
            queue = PomBridge.pomCreateQueue(PomBridge.device());
        }
        return queue;
    }

    public static long commandBuffer() { return cb; }

    /**
     * cb 懒开：draw/upload/present 共用的本帧唯一 MTLCommandBuffer。
     * 建立瞬间把挂起上传编码在同 cb 头部（先于一切 render pass——R4 保序）。
     * A1：新 cb 前先做在飞深度节流——signaled &lt; committed-3 时阻塞等旧帧。
     */
    public static long ensureCommandBuffer() {
        if (cb != 0) return cb;
        if (queue() == 0) return 0;
        PomHot.hit("cbNew");
        if (inflightEvt == 0) inflightEvt = PomBridge.pomEventCreate(PomBridge.device());
        if (inflightEvt != 0) {
            long need = committed - MAX_INFLIGHT;
            if (need > 0 && PomBridge.pomEventValue(inflightEvt) < need) {
                PomStats.hit("evtWaitBlock"); PomHot.hit("cbWait");
                long w0 = PomHot.t();
                if (PomBridge.pomEventWait(inflightEvt, need, 5000) == 0) {
                    PomStats.hit("evtWaitTimeout");
                }
                PomHot.te("evtW", w0);
            }
        }
        long c0 = PomHot.t();
        cb = PomBridge.pomCmdBegin(queue);
        PomHot.te("cmdB", c0);
        if (cb != 0) {
            PomFacade.currentCb = cb;
            long u0 = PomHot.t();
            PomFacade.UPLOADS.flush(cb);
            PomHot.te("upFl", u0);
        }
        return cb;
    }

    /**
     * 帧提交封装（PomPresentLoop 唯一 commit 入口）：信号先行（值=committed+1），
     * commit 后推进序号；pom.sync=1 时同步等本帧完成（金标准慢路径）。
     */
    public static void commitFrame(long commandBuffer) {
        if (inflightEvt != 0) {
            PomBridge.pomEventSignal(commandBuffer, inflightEvt, committed + 1);
        }
        long c0 = PomHot.t();
        PomBridge.pomCmdCommit(commandBuffer);
        PomHot.te("cmt", c0);
        committed++;
        if (inflightEvt != 0 && PomConfig.current().sync()) {
            PomStats.hit("evtSync");
            long w0 = PomHot.t();
            if (PomBridge.pomEventWait(inflightEvt, committed, 5000) == 0) {
                PomStats.hit("evtWaitTimeout");
            }
            PomHot.te("evtS", w0);
        }
    }

    /**
     * I-29（Asahi §7 fence 审计）：blocking wait 前的在飞提交保证。
     * fence seq=committed+1 的 signal 只在下一次 commitFrame 编码——渲染线程
     * 阻塞等一个未提交的 seq 必 5s 超时（死锁窗口）。seq 未落任何已提交 cb 时
     * 强制中段提交：多 cb/帧合法（committed 逐次递增，retire 4 槽环按 commit
     * 轮转仍 ≥MAX_INFLIGHT 深度；cb==0 时补一个空 cb 编码 signal 等价 Asahi
     * 「fence 绑最近提交 batch」）。seq ≤committed 的调用方直接等即可。
     */
    public static void flushForWait(long seq) {
        if (seq != committed + 1) return;
        long c = cb != 0 ? cb : ensureCommandBuffer();
        if (c == 0) return;
        endEncoder();
        PomStats.hit("fenceFlush");
        commitFrame(c);
        onCommitted();
    }

    /** 结束当前 render enc（present/commit/blit/新 pass 前的唯一收口）。 */
    public static void endEncoder() {
        if (PomFacade.currentEnc != 0) {
            long e0 = PomHot.t();
            PomBridge.pomEncEnd(PomFacade.currentEnc);
            PomHot.te("encE", e0);
            PomFacade.currentEnc = 0;
            PomHot.hit("encEnd");
        }
        passFbo = -1;
    }

    /** cb commit 后复位（PresentLoop 调用点：pomCmdCommit 返回后立即）。 */
    public static void onCommitted() {
        cb = 0;
        PomFacade.currentCb = 0;
        PomFacade.currentEnc = 0;
        passFbo = -1;
        fboDirty = false;
        synchronized (retired) {
            retireSlot = (retireSlot + 1) & 3;
            for (long h : retired[retireSlot]) PomBridge.pomRelease(h);
            retired[retireSlot].clear();
        }
    }

    /** FBO 附件写入通报（PomFacade.fboAttachTexture 调用）。 */
    public static void onFboAttach(int fbo) {
        if (fbo == passFbo) fboDirty = true;
    }

    /** 挂起 clear：fbo → mask + 清屏值快照（_clear 调用时刻的 clearColor/clearDepth，
     *  审计 M-1：openPass 读活值会被后来的 clearColor 串色；P1d G3：Fabulous 帧
     *  连续 ≥6 个异 FBO clear，单槽会丢——改 per-FBO 表）。 */
    private static final class PendingClear {
        int mask;
        float r, g, b, a;
        double d;
        int s;
    }
    private static final java.util.Map<Integer, PendingClear> pendingClears =
            new java.util.HashMap<>();

    /**
     * glClear 语义（I-33 语义翻译）：GL 里 clear 是**即时写**——发生在调用
     * 时刻，其后的 blit/采样/draw 都必须看到已清内容。Metal 侧等价物 =
     * 当下一个 clear-only render pass（loadAction=clear 开即收）。
     *
     * 不走「挂起到下一同-FBO pass 的 loadAction」的合并：defer 模型要求
     * 「本帧同 FBO 必有 draw 且期间无人读/写该 FBO」两个前提，vanilla 不
     * 保证（FABULOUS 辅 target 常态零 draw + post chain 帧内采样），漏一个
     * 消费点就是一个滞留 bug。pendingClears 退化为**物化失败兜底**（cb/
     * 附件未就绪），由 openPass 消费 / blit 守卫 / 帧界 drain 三层托底。
     *
     * 快照在 requestClear 时刻落账（R5：per-bit，只记本次 mask 覆盖位）。
     */
    public static void requestClear(int glMask) {
        PendingClear pc = pendingClears.computeIfAbsent(PomFacade.drawFbo,
                k -> new PendingClear());
        pc.mask |= glMask;
        if ((glMask & 16384) != 0) {
            pc.r = PomFacade.clearR; pc.g = PomFacade.clearG;
            pc.b = PomFacade.clearB; pc.a = PomFacade.clearA;
        }
        if ((glMask & 256) != 0) pc.d = PomFacade.clearD;
        if ((glMask & 1024) != 0) pc.s = PomFacade.clearS;
        PomHot.hit("clear");
        if (PomFacade.currentEnc != 0) endEncoder();
        // 即时物化：桥就绪且 cb 可建则此刻落 clear-only pass；否则 pending
        // 留存走兜底链。
        if (PomBridge.state() == PomBridge.State.READY
                && ensureCommandBuffer() != 0) {
            materializePending(PomFacade.drawFbo);
        }
    }

    /**
     * 单 FBO 挂起 clear 的物化——clear-only pass（开即收，loadAction=clear
     * 即完成语义）。FBO/附件不可解析时摘除 pending（无可物化对象）；enc
     * 开不成则保留（M-2：下次消费点重试）。
     */
    private static void materializePending(int fboId) {
        PendingClear pc = pendingClears.get(fboId);
        if (pc == null || cb == 0) return;
        PomFramebuffer fb = PomFacade.FBOS.lookup(fboId);
        if (fb == null) { pendingClears.remove(fboId); return; }
        PomTexture color = fb.colorTex(0) != 0
                ? PomFacade.resolveTex((int) fb.colorTex(0)) : null;
        PomTexture depth = fb.depthTex() != 0
                ? PomFacade.resolveTex((int) fb.depthTex()) : null;
        if (color == null && depth == null) { pendingClears.remove(fboId); return; }
        PomTexture stencil = resolveStencil(fb, depth);
        if (PomFacade.currentEnc != 0) endEncoder();
        if (openPass(fboId, fb, color, depth, stencil)) {
            endEncoder(); // 零 draw pass：loadAction 已物化，立即收口让位
            PomStats.hit("clearMtlz");
        }
    }

    /**
     * 帧界兜底：flipFrame present 前调用，把全表残余 pending（仅物化失败
     * 留存者）逐条落成 clear-only pass。正常路径 requestClear 已即时物化，
     * 此处常规应为空表。
     */
    public static void drainPendingClears() {
        if (pendingClears.isEmpty()) return;
        for (int fboId : pendingClears.keySet().toArray(new Integer[0])) {
            materializePending(fboId);
        }
    }

    /**
     * _glDrawElements 主路径。返回是否真实编码（false=skip，原因进 PomStats）。
     */
    public static void drawElements(int mode, int count, int type, long offset) {
        PomStats.hit("drawElements"); PomHot.hit("de");
        if (count <= 0) { skip("empty"); return; }
        // GL_TRIANGLE_FAN(6)：Metal 无 fan 拓扑——展开为三角索引走同一 drawIndexed
        // 路径（管线/vtxDesc/纹理全不动，仅索引来源换成 scratch arena，§C#2）。
        boolean fan = mode == 6;
        if (fan && count < 3) { PomStats.hit("drawFanTiny"); return; } // <3 顶点零三角形——合法空 draw
        int prim = fan ? PomMtl.PRIM_TRIANGLE : PomMtl.primitiveType(mode);
        if (prim < 0) { skip("mode" + mode); return; }
        int idxType = PomMtl.indexType(type);
        if (idxType < 0) { skip("idxType" + type); return; }
        if (PomBridge.state() != PomBridge.State.READY) { skip("bridge"); return; }
        if (ensureCommandBuffer() == 0) { skip("cb"); return; }

        // ---- program stage 物化（未物化→skip 计数，不许 crash）----
        com.pixelonmetal.shader.PomProgram prog = PomPrograms.get(PomFacade.currentProgram);
        if (prog == null) {
            skip("program"); PomStats.hit("drawSkip.p" + PomFacade.currentProgram);
            if (PomStats.hitOnce("progOwner." + PomFacade.currentProgram)) {
                com.pixelonmetal.PixelOnMetal.LOGGER.info(
                        "[pixelonmetal] PROG_OWNER p{} <- {}", PomFacade.currentProgram,
                        PomFacade.progOwner(PomFacade.currentProgram));
            }
            return;
        }
        // I-17：GL_COLOR_LOGIC_OP → framebuffer-fetch fragment 变体。
        // GL 语义：逻辑操作码替代 blending（blend 结果作 src；唯一实际用户
        // gui_text_highlight 的 srcAlpha=1 → blended==src）——故 desc 侧
        // blend enable 位清零。变体不可用时回退基础 ffn（保留半透明 blend
        // 近似——半透明蓝框仍优于全丢）。
        int logicOp = PomFacade.logicOpEnabled ? PomFacade.logicOp : 0;
        long vfn = prog.vertexFunction();
        long ffn = logicOp != 0 ? prog.fragmentFunctionLogic(logicOp)
                : prog.fragmentFunction();
        int logicOpKey = logicOp;
        if (ffn <= 0 && logicOp != 0) {
            PomStats.hit("logicOp.noVar");
            ffn = prog.fragmentFunction();
            logicOpKey = 0;                    // 回退基础 ffn：保留半透明 blend 近似
        }
        if (vfn <= 0 || ffn <= 0) { skip("stage"); return; }

        // ---- drawFbo 附件解析（resolveTex 惰性物化：桥前建的 RenderTarget 补票）----
        PomFramebuffer fb = PomFacade.FBOS.lookup(PomFacade.drawFbo);
        if (fb == null) { skip("fbo"); return; }
        PomTexture color = fb.colorTex(0) != 0
                ? PomFacade.resolveTex((int) fb.colorTex(0)) : null;
        PomTexture depth = fb.depthTex() != 0
                ? PomFacade.resolveTex((int) fb.depthTex()) : null;
        if (color == null && depth == null) { skip("attach"); return; }
        PomTexture stencil = resolveStencil(fb, depth); // G2
        // GL 完整性语义：FBO 尺寸由附件推导——桥前 attach 时纹理未物化拿不到尺寸的，
        // 此处 draw 前按已解析附件回写（scissor/viewport-Y 换算依赖 fb 尺寸）。
        int fbw = color != null ? Math.max(1, color.width() >> fb.colorLevel(0))
                : Math.max(1, depth.width() >> fb.depthLevel());   // G4：按附件级折算
        int fbh = color != null ? Math.max(1, color.height() >> fb.colorLevel(0))
                : Math.max(1, depth.height() >> fb.depthLevel());
        if (fb.width() != fbw || fb.height() != fbh) fb.setSize(fbw, fbh);

        // ---- VAO 影子 → vtxDesc / buffer 组（提前于上传 flush：
        //      fan 的 expandFan 是 CPU 直读，需先定位 indexBuf）----
        PomVertexArray vao = PomFacade.vao();
        PomVertexArray.Desc desc = vao.buildDesc();
        if (desc.badFmt > 0) { skip("vfmt"); return; }
        PomBuffer indexBuf = vao.indexBuf() != 0 ? PomFacade.resolveBuf(vao.indexBuf()) : null;
        if (indexBuf == null || indexBuf.handle() == 0 || indexBuf.released()) {
            skip("ibuf"); traceSkipId("IB", vao.indexBuf()); return;
        }
        long ib = indexBuf.handle(), ibSize = indexBuf.size();

        // ---- 挂起上传优先于 draw（纹理须在采样前完成 staging→tex blit）----
        if (PomFacade.UPLOADS.pendingCount() > 0) {
            // R1：fan 源 indexBuf 若有未落 blit 的字节上传（fake-map unmap /
            // 非 fresh bufferData 队列路径），先 CPU 直写+摘队——否则 expandFan
            // 在 encode 时读到 blit 执行前的陈旧索引。shared 存储直写即在飞
            // cb 后编码的 draw 天然可见，语义等价。
            if (fan) {
                long sp = PomBridge.pomBufContents(ib);
                if (sp != 0 && PomFacade.UPLOADS.applyBufCpu(ib, sp, ibSize)) {
                    PomStats.hit("fanApply");
                }
            }
            endEncoder(); // blit enc 与 render enc 互斥
            PomFacade.UPLOADS.flush(cb);
        }
        // P2-R1 前置：expandFan 按 offset+count 读 indexBuf——fan 前就对界。
        if (offset < 0 || count <= 0
                || offset + (long) count * (idxType == PomMtl.IDX_U16 ? 2 : 4) > ibSize) {
            skip("irange"); return;
        }
        if (fan) {
            long io = expandFan(indexBuf, type, offset, count); // 产物=arena 区段偏移
            if (io < 0) { skip("fanbuf"); return; }
            ib = fanArena;
            ibSize = fanArenaCap;
            offset = io;
            count = (count - 2) * 3;
            idxType = PomMtl.IDX_U32;
        }
        // P2-R1：索引区间先验——offset+count*elem 越 ibSize 时 GL 读垃圾而
        // Metal 校验炸进程；越界按 skip 计数拒传（与 INC-11/25 拒传原则同源）。
        long elemSize = idxType == PomMtl.IDX_U16 ? 2 : 4;
        if (offset < 0 || count <= 0 || offset + (long) count * elemSize > ibSize) {
            skip("irange"); return;
        }
        // VTX_H/VTX_S scratch 复用（渲染线程独占）——免每 draw 双数组分配（churn 治理）
        int nb = desc.buffers.length;
        if (nb > VTX_H.length) { skip("vbufn"); return; }
        long[] vtxBuf = VTX_H, vtxSz = VTX_S;
        for (int g = 0; g < nb; g++) {
            PomBuffer b = PomFacade.resolveBuf(desc.buffers[g]);
            if (b == null || b.handle() == 0 || b.released()) {
                skip("vbuf"); traceSkipId("VB", desc.buffers[g]); return;
            }
            vtxBuf[g] = b.handle();
            vtxSz[g] = b.size();
        }
        long vtxDesc = PomPipelineCache.vtxDesc(desc.fingerprint, desc.attribs, desc.layouts);
        if (vtxDesc == 0) { skip("vtxdesc"); return; }

        // ---- pipeline / dss key ----
        long blendPacked = PomMtl.packBlend(PomFacade.blendEnabled,
                PomMtl.blendFactor(PomFacade.srcRGBFactor),
                PomMtl.blendFactor(PomFacade.dstRGBFactor),
                PomMtl.blendOp(PomFacade.blendEquation),
                PomMtl.blendFactor(PomFacade.srcAlphaFactor),
                PomMtl.blendFactor(PomFacade.dstAlphaFactor),
                PomMtl.blendOp(PomFacade.blendEquation),
                PomMtl.writeMask(PomFacade.maskR, PomFacade.maskG,
                        PomFacade.maskB, PomFacade.maskA));
        if (logicOpKey != 0) {
            blendPacked &= ~1L;               // 逻辑操作码替代 blending：关 enable 位
            if (PomFacade.blendEnabled) PomStats.hit("logicOp.blend");
        }
        int colorFmt = color != null ? color.format() : 0;
        int depthFmt = depth != null ? depth.format() : 0;
        long rps = PomPipelineCache.rpsFast(vfn, ffn, blendPacked, vtxDesc,
                colorFmt, depthFmt,
                stencil != null ? stencil.format() : 0, logicOpKey);
        if (rps == 0) { skip("rps"); return; }
        int cmp = PomFacade.depthTestEnabled ? PomMtl.compareFunc(PomFacade.depthFunc)
                : PomMtl.CMP_ALWAYS;
        int wr = PomFacade.depthTestEnabled && PomFacade.depthMask ? 1 : 0;
        long dss = PomPipelineCache.dss(cmp, wr);
        if (dss == 0) { skip("dss"); return; }

        // ---- enc 懒开 / FBO 切换 ----
        if (PomFacade.currentEnc == 0) {
            if (!openPass(fb, color, depth, stencil)) { skip("pass"); return; }
        } else if (PomFacade.drawFbo != passFbo || fboDirty) {
            endEncoder();
            if (!openPass(fb, color, depth, stencil)) { skip("pass"); return; }
        }
        long enc = PomFacade.currentEnc;

        // ---- 状态下发（enc 级短路）----
        long r0 = PomHot.t();
        if (!pushRaster(enc, fb)) { PomHot.te("rast", r0); skip("scissor0"); return; }
        PomHot.te("rast", r0);

        if (rps != sentPipeline) {
            long t0 = PomHot.t();
            PomBridge.pomRpeSetPipeline(enc, rps);
            PomHot.te("setP", t0);
            sentPipeline = rps; PomHot.hit("pipeSw");
        }
        if (dss != sentDss) {
            long t0 = PomHot.t();
            PomBridge.pomRpeSetDss(enc, dss);
            PomHot.te("setD", t0);
            sentDss = dss; PomHot.hit("dssSw");
        }
        long v0 = PomHot.t();
        for (int g = 0; g < nb; g++) {
            // offset 恒 0（§E2a）；影子去重口，仅实际下发计 vbufS
            if (setVbo(enc, g, vtxBuf[g], 0)) PomHot.hit("vbufS");
        }
        PomHot.te("setV", v0);
        long p0 = PomHot.t();
        pushTextures(enc);
        PomHot.te("pushTex", p0);
        long u0 = PomHot.t();
        PomPrograms.flush(PomFacade.currentProgram, enc); // UBO→buffer(29) v/f 双侧
        PomHot.te("uboF", u0);

        long d0 = PomHot.t();
        PomBridge.pomRpeDrawIndexed(enc, prim, idxType,
                ib, offset, count);
        PomHot.te("dEnc", d0);
        PomStats.hit("drawIndexed"); PomHot.hit("draw");
        PomStats.hitDrawFbo(PomFacade.drawFbo); // 验收诊断：draw 目标分布（整型键快道）
        if (frameNo == dumpFrame) {
            guiDump(mode, count, idxType, offset, prog, desc, ib, ibSize,
                    vtxBuf, vtxSz, nb, fbw, fbh);
        }
    }

    /**
     * P2/m3：Embeddium chunk 批绘制——PomDrawCommandList.multiDrawElementsBaseVertex 物化端。
     * 一次调用 = 一个 MultiDrawBatch：pass/pipeline/vbuf/UBO 每批只下发一次，
     * 批内逐命令 drawIndexedBV（baseVertex=GL 顶点偏移语义，单位顶点非字节；
     * pElementPointer=EBO 内字节偏移——GL pointer 语义同款）。
     *
     * 防御：indexOffset/count 逐条对 ibSize 先验、baseVertex 对 vboSize 先验——
     * 越界命令拒传计数（Metal 校验崩进程 vs GL 读垃圾，同 §E 拒传原则）。
     * chunk mesh 数据由 Embeddium 记账保证，此层是崩溃边界不是正确性边界。
     *
     * L2v2：draw 前 PomMergeCache.prepare 拦截——命中则恒定 1 条
     * drawIndexedPrimitives（baseVertex 已烘进持久 u32 索引流，c989e4e）；
     * 未命中/复杂/未落地回退 BVN 原路（pom.merge=0 急停）。
     */
    public static void drawChunkBatch(long vboH, long vboSize,
            int[] attribs, int[] layouts, long vdescFp, int fmt, int progId,
            long iboH, long iboSize, int prim, int idxType,
            long pElemPtr, long pElemCount, long pBaseVertex, int batchSize,
            Object tessKey) {
        PomStats.hit("chunk.batch"); PomHot.hit("chunkB");
        if (PomBridge.state() != PomBridge.State.READY) { skip("c.bridge"); return; }
        if (ensureCommandBuffer() == 0) { skip("c.cb"); return; }
        if (vboH == 0 || iboH == 0 || batchSize <= 0) { skip("c.args"); return; }

        com.pixelonmetal.compat.PomChunkProgram prog =
                com.pixelonmetal.compat.PomChunkProgram.of(progId);
        long vfn = prog.vfn(fmt), ffn = prog.ffn();
        if (vfn <= 0 || ffn <= 0 || prog.failed()) { skip("c.stage"); return; }

        // ---- drawFbo 附件解析（与 drawElements 同 preamble）----
        PomFramebuffer fb = PomFacade.FBOS.lookup(PomFacade.drawFbo);
        if (fb == null) { skip("c.fbo"); return; }
        PomTexture color = fb.colorTex(0) != 0
                ? PomFacade.resolveTex((int) fb.colorTex(0)) : null;
        PomTexture depth = fb.depthTex() != 0
                ? PomFacade.resolveTex((int) fb.depthTex()) : null;
        if (color == null && depth == null) { skip("c.attach"); return; }
        PomTexture stencil = resolveStencil(fb, depth); // G2
        int fbw = color != null ? Math.max(1, color.width() >> fb.colorLevel(0))
                : Math.max(1, depth.width() >> fb.depthLevel());   // G4：按附件级折算
        int fbh = color != null ? Math.max(1, color.height() >> fb.colorLevel(0))
                : Math.max(1, depth.height() >> fb.depthLevel());
        if (fb.width() != fbw || fb.height() != fbh) fb.setSize(fbw, fbh);

        // ---- L2v2 合并索引 prepare（须在 flush 前——pending 覆盖视图
        //  只在出队前可见；净批走已烘持久索引，脏批原地重烘）----
        int vStride = layouts.length > 1 ? layouts[1] : 20;
        long[] merged = com.pixelonmetal.compat.PomMergeCache.prepare(
                tessKey, progId, prim, idxType, vStride,
                iboH, iboSize, vboH, vboSize,
                pElemPtr, pElemCount, pBaseVertex, batchSize);

        // ---- 挂起上传优先（图集 staging→tex blit 须在采样前完）----
        if (PomFacade.UPLOADS.pendingCount() > 0) {
            endEncoder();
            PomFacade.UPLOADS.flush(cb);
        }

        long vtxDesc = PomPipelineCache.vtxDesc(vdescFp, attribs, layouts);
        if (vtxDesc == 0) { skip("c.vtxdesc"); return; }

        long blendPacked = PomMtl.packBlend(PomFacade.blendEnabled,
                PomMtl.blendFactor(PomFacade.srcRGBFactor),
                PomMtl.blendFactor(PomFacade.dstRGBFactor),
                PomMtl.blendOp(PomFacade.blendEquation),
                PomMtl.blendFactor(PomFacade.srcAlphaFactor),
                PomMtl.blendFactor(PomFacade.dstAlphaFactor),
                PomMtl.blendOp(PomFacade.blendEquation),
                PomMtl.writeMask(PomFacade.maskR, PomFacade.maskG,
                        PomFacade.maskB, PomFacade.maskA));
        int colorFmt = color != null ? color.format() : 0;
        int depthFmt = depth != null ? depth.format() : 0;
        long rps = PomPipelineCache.rpsFast(vfn, ffn, blendPacked, vtxDesc,
                colorFmt, depthFmt,
                stencil != null ? stencil.format() : 0, 0); // chunk 路径无 logicOp
        if (rps == 0) { skip("c.rps"); return; }
        int cmp = PomFacade.depthTestEnabled ? PomMtl.compareFunc(PomFacade.depthFunc)
                : PomMtl.CMP_ALWAYS;
        int wr = PomFacade.depthTestEnabled && PomFacade.depthMask ? 1 : 0;
        long dss = PomPipelineCache.dss(cmp, wr);
        if (dss == 0) { skip("c.dss"); return; }

        if (PomFacade.currentEnc == 0) {
            if (!openPass(fb, color, depth, stencil)) { skip("c.pass"); return; }
        } else if (PomFacade.drawFbo != passFbo || fboDirty) {
            endEncoder();
            if (!openPass(fb, color, depth, stencil)) { skip("c.pass"); return; }
        }
        long enc = PomFacade.currentEnc;
        PomStats.hitDrawFbo(PomFacade.drawFbo); // 自查报告补强：chunk 批的 FBO 目标分布纳入 drawFbo.* 段

        long r0 = PomHot.t();
        if (!pushRaster(enc, fb)) { PomHot.te("rast", r0); skip("c.scissor0"); return; }
        PomHot.te("rast", r0);
        if (rps != sentPipeline) {
            long t0 = PomHot.t();
            PomBridge.pomRpeSetPipeline(enc, rps);
            PomHot.te("setP", t0);
            sentPipeline = rps; PomHot.hit("pipeSw");
        }
        if (dss != sentDss) {
            long t0 = PomHot.t();
            PomBridge.pomRpeSetDss(enc, dss);
            PomHot.te("setD", t0);
            sentDss = dss; PomHot.hit("dssSw");
        }
        long v0 = PomHot.t();
        if (setVbo(enc, 0, vboH, 0)) PomHot.hit("vbufS");
        PomHot.te("setV", v0);
        // boundTex[0]=图集→tex0/smp0、boundTex[1]=lightmap→tex1/smp1（v/f 双侧下发——
        // chunk VS 采样 lightmap 靠 vertex 侧 texture(1)/sampler(1)）。
        long p0 = PomHot.t();
        pushTextures(enc);
        PomHot.te("pushTex", p0);
        long u0 = PomHot.t();
        // L2v2②：buffer(1) 归 chunk UBO 独有——(owner,UNIFORM_GEN) 全同
        // 即跳过整段 flushUbo（重打包+v/f 2 次 setBytes 穿越全省）。
        long ug = com.pixelonmetal.compat.PomGl.uniformGen();
        if (sentUboOwner != prog || sentUboGen != ug) {
            prog.flushUbo(enc);
            sentUboOwner = prog; sentUboGen = ug;
            PomHot.hit("uboSnd"); // 实际下发计数（uboF=调用含跳过，两者差=去重省量）
        }
        PomHot.te("uboF", u0);


        // ---- draw：L2v2 合并索引命中→恒定 1 条 drawIndexedPrimitives
        //  （baseVertex 已烘进 u32 索引流）；未命中→BVN native 循环逐条。 ----
        long d0 = PomHot.t();
        long bvn;
        if (merged != null) {
            if (merged[1] > 0) {
                PomBridge.pomRpeDrawIndexed(enc, prim, PomMtl.IDX_U32,
                        merged[0], 0, merged[1]);
            }
            bvn = ((merged[1] > 0 ? 1L : 0L) << 32) | merged[2];
            PomStats.add("merge.fold", batchSize);
            PomHot.te("dMerge", d0);
        } else {
            bvn = PomBridge.pomRpeDrawIndexedBVN(enc, prim, idxType,
                    iboH, iboSize, vboSize, vStride,
                    pElemPtr, pElemCount, pBaseVertex, batchSize);
            PomHot.te("dBvn", d0);
        }
        if (bvn < 0) { skip("c.bvn"); return; }
        PomStats.add("chunk.draw", bvn >>> 32);
        PomHot.add("draw", bvn >>> 32); // 帧级 draw 口径与单 draw 一致（批内命令数）
        PomStats.add("chunk.rangeSkip", bvn & 0xFFFFFFFFL);

        // ---- 延迟重扫（commit 后 CPU 读回才可信；CHUNK_FIRST 的零值可能只是时序伪影） ----
        long draws = PomStats.get("chunk.draw");
        if (chunkScanIdx < CHUNK_SCAN_AT.length && draws >= CHUNK_SCAN_AT[chunkScanIdx]) {
            String key = "CHUNK_SCAN_" + chunkScanIdx;
            chunkScanIdx++;
            StringBuilder vd = new StringBuilder();
            long vp = PomBridge.pomBufContents(vboH);
            long ip = PomBridge.pomBufContents(iboH);
            int stride = layouts.length > 1 ? layouts[1] : 20;
            if (vp != 0) {
                for (long off = 0; off < vboSize; off += 1024 * 1024) {
                    vd.append('@').append(off).append('=');
                    vd.append(org.lwjgl.system.MemoryUtil.memGetInt(vp + off)).append(',');
                }
            }
            // 逐命令：首/中/尾三个命令的 index 内容与目标顶点——判断缺面是数据缺失还是解码错
            StringBuilder cd = new StringBuilder();
            int[] picks = {0, batchSize / 2, batchSize - 1};
            for (int ci : picks) {
                if (ci < 0 || ci >= batchSize) continue;
                long ep = org.lwjgl.system.MemoryUtil.memGetAddress(pElemPtr + ci * 8L);
                int bvc = org.lwjgl.system.MemoryUtil.memGetInt(pBaseVertex + ci * 4L);
                cd.append("[c").append(ci).append(" ep=").append(ep).append(" bv=").append(bvc)
                  .append(" idx=");
                if (ip != 0) for (int j = 0; j < 4; j++) {
                    cd.append(org.lwjgl.system.MemoryUtil.memGetInt(ip + ep + j * 4L)).append(',');
                }
                cd.append(" vtx=");
                if (vp != 0) {
                    long vb = vp + bvc * (long) stride;
                    for (int j = 0; j < 3; j++)
                        cd.append(org.lwjgl.system.MemoryUtil.memGetFloat(vb + j * 4L)).append(',');
                    // color@12(uchar4) packed@24(uint)——黑块鉴别：light/color 字段是否异常
                    int col = org.lwjgl.system.MemoryUtil.memGetInt(vb + 12L);
                    cd.append("col=").append(col & 0xFF).append(',')
                      .append((col >>> 8) & 0xFF).append(',')
                      .append((col >>> 16) & 0xFF).append(',')
                      .append((col >>> 24) & 0xFF);
                    cd.append(" pkd=").append(org.lwjgl.system.MemoryUtil.memGetInt(vb + 24L));
                }
                cd.append(']');
            }
            StringBuilder ad = new StringBuilder();
            for (int v : attribs) ad.append(v).append(',');
            StringBuilder ld = new StringBuilder();
            for (int v : layouts) ld.append(v).append(',');
            PomTexture t0 = PomFacade.resolveTex(PomFacade.boundTex[0]);
            PomTexture t1 = PomFacade.resolveTex(PomFacade.boundTex[1]);
            PomState.markKV(key, "vbo=" + vboH + "/" + vboSize
                    + " ibo=" + iboH + "/" + iboSize + " fmt=" + fmt
                    + " t0=" + PomFacade.boundTex[0] + "→" + (t0 != null ? t0.handle() : -1)
                    + " t1=" + PomFacade.boundTex[1] + "→" + (t1 != null ? t1.handle() : -1)
                    + " atr{" + ad + "} lay{" + ld + "} vb{" + vd + "} cmds" + cd);
        }
    }

    private static int chunkScanIdx = 0;
    private static final long[] CHUNK_SCAN_AT = {50_000, 300_000, 1_000_000, 3_000_000};

    /**
     * G2：stencil 附件解析——显式 stencilTex 槽优先；DS 合并格式（260）
     * 的 depth 纹理强制双挂同纹理（Metal 规则：合并格式两端须同一纹理）。
     * 非 stencil-capable 格式（无 stencil 平面）拒绝下发——防 Metal 校验崩。
     */
    private static PomTexture resolveStencil(PomFramebuffer fb, PomTexture depth) {
        PomTexture st = fb != null && fb.stencilTex() != 0
                ? PomFacade.resolveTex((int) fb.stencilTex()) : null;
        if (st == null && depth != null && depth.format() == 260) st = depth;
        if (st == null || st.handle() == 0 || st.released()) return null;
        int f = st.format();
        return f == 260 || f == 253 || f == 262 || f == 255 ? st : null;
    }

    /**
     * pass 物化：附件表 → passDesc；loadAction=挂起 clear ? clear : load；
     * store 恒 store（FBO 内容跨 pass/帧存活）。挂起 clear 一经物化即消费。
     */
    private static boolean openPass(PomFramebuffer fb, PomTexture color,
                                    PomTexture depth, PomTexture stencil) {
        return openPass(PomFacade.drawFbo, fb, color, depth, stencil);
    }

    private static boolean openPass(int fboId, PomFramebuffer fb, PomTexture color,
                                    PomTexture depth, PomTexture stencil) {
        long pd = PomBridge.pomPassDescCreate();
        if (pd == 0) return false;
        // 挂起 clear 只物化到其目标 FBO 的 pass（per-FBO 表查取；快照值随记录走）
        PendingClear pc = pendingClears.get(fboId);
        int pend = pc != null ? pc.mask : 0;
        if (color != null) {
            boolean cc = (pend & 16384) != 0; // GL_COLOR_BUFFER_BIT
            PomBridge.pomPassSetColor(pd, 0, color.handle(),
                    cc ? PomMtl.LOAD_CLEAR : PomMtl.LOAD_LOAD, PomMtl.STORE_STORE,
                    fb != null ? fb.colorLevel(0) : 0,
                    fb != null ? fb.colorSlice(0) : 0,
                    pc != null ? pc.r : PomFacade.clearR,
                    pc != null ? pc.g : PomFacade.clearG,
                    pc != null ? pc.b : PomFacade.clearB,
                    pc != null ? pc.a : PomFacade.clearA);
            // P1c 诊断：per-fbo pass load/store 分布（验收后裁）
            PomStats.hitPassFbo(fboId, cc);
        }
        if (depth != null) {
            boolean cd = (pend & 256) != 0;   // GL_DEPTH_BUFFER_BIT
            PomBridge.pomPassSetDepth(pd, depth.handle(),
                    cd ? PomMtl.LOAD_CLEAR : PomMtl.LOAD_LOAD, PomMtl.STORE_STORE,
                    pc != null ? pc.d : PomFacade.clearD,
                    fb != null ? fb.depthLevel() : 0,
                    fb != null ? fb.depthSlice() : 0);
        }
        if (stencil != null) {                // G2：GL_STENCIL_BUFFER_BIT=1024
            boolean cs = (pend & 1024) != 0;
            PomBridge.pomPassSetStencil(pd, stencil.handle(),
                    cs ? PomMtl.LOAD_CLEAR : PomMtl.LOAD_LOAD, PomMtl.STORE_STORE,
                    pc != null ? pc.s : PomFacade.clearS,
                    fb != null ? fb.stencilLevel() : 0,
                    fb != null ? fb.stencilSlice() : 0);
        }
        long b0 = PomHot.t();
        long enc = PomBridge.pomRpeBegin(cb, pd);
        PomHot.te("encB", b0);
        PomBridge.pomRelease(pd); // enc 已拷贝附件表——Java retain 即放（§E1）
        if (enc == 0) return false; // begin 失败不消费 pending（M-2：下次 draw 重试物化）
        pendingClears.remove(fboId);
        PomFacade.currentEnc = enc;
        passFbo = fboId;
        fboDirty = false;
        resetSent();
        PomHot.hit("encRe");           // pass 物化=帧级 enc 重开计数（批量化核心读数）
        return true;
    }

    /** enc 重开后全部状态标记失效（Metal encoder 不继承上个 enc 状态）。 */
    private static void resetSent() {
        sentPipeline = sentDss = -1;
        sentCull = sentWinding = -1;
        sentVpW = sentVpH = sentScW = sentScH = -1;
        sentDepthBias = false;
        sentBlendColor = false;
        java.util.Arrays.fill(sentTex, null);
        java.util.Arrays.fill(sentSmp, -1L);
        java.util.Arrays.fill(sentVbo, -1L);
        java.util.Arrays.fill(sentVboOff, -1L);
        java.util.Arrays.fill(sentTexId, -1);
        java.util.Arrays.fill(sentTexGen, -1L);
        sentUboOwner = null;
        sentUboGen = -1;
    }

    /** vertex buffer 绑定的唯一下发口（影子去重）——全调用点必经此，
     *  漏一条直调 pomRpeSetVertexBuffer 即影子失调。off 参与比对（同柄
     *  不同 offset 属不同绑定）。返 true=实际下发。 */
    private static boolean setVbo(long enc, int idx, long buf, long off) {
        if (idx >= 0 && idx < sentVbo.length
                && sentVbo[idx] == buf && sentVboOff[idx] == off) return false;
        PomBridge.pomRpeSetVertexBuffer(enc, idx, buf, off);
        if (idx >= 0 && idx < sentVbo.length) {
            sentVbo[idx] = buf; sentVboOff[idx] = off;
        }
        // Metal buffer 表槽位 buffer/bytes 同占——绑 idx=1 顶掉 chunk UBO，
        // UBO 影子须同步作废（fragment 侧无 setFragmentBuffer(idx=1) 调用面）。
        if (idx == com.pixelonmetal.compat.PomChunkProgram.UBO_INDEX) {
            sentUboOwner = null;
        }
        return true;
    }

    /** 旁路 vertex-table 写（setVertexBytes/setVertexBuffer 直调）的配套
     *  失效口：Metal 槽位 buffer/bytes 同占，bytes 写会顶掉 vbo 绑定——
     *  影子不戳则下次同参绑定被误判 skip（审计 B 项：flushUbo idx=1 /
     *  PomUboShadow idx=29 两写点均须挂）。 */
    public static void vboShadowInvalidate(int idx) {
        if (idx >= 0 && idx < sentVbo.length) {
            sentVbo[idx] = -1; sentVboOff[idx] = -1;
        }
    }

    /**
     * 光栅/视口下发（短路）：
     * **fb 按 GL 布局存储**（FLIP_VERTEX_Y 在 vertex 端翻 NDC + present 采样
     * 翻回，surface.swift presentMsl 注释）——fb 行号即 GL y（底向上），
     * GL viewport/scissor 的底向坐标直接等于 Metal 附件行号：**恒等直传，
     * 不做 th-y-h 换算**（旧换算假设 top-down 存储 = 双重翻转，列表 scissor
     * 整体上移 76px 致顶缺口+底溢出，镜像签名 128/204 实测证实）。
     * scissor 与 renderArea 求交（§C15）。
     */
    private static boolean pushRaster(long enc, PomFramebuffer fb) {
        int tw = Math.max(1, fb.width());
        int th = Math.max(1, fb.height());
        // viewport：影子未设（w=0）按全幅；fb GL 布局 → GL y 恒等直传
        int vx = PomFacade.viewport[0], vy = PomFacade.viewport[1];
        int vw = PomFacade.viewport[2] != 0 ? PomFacade.viewport[2] : tw;
        int vh = PomFacade.viewport[3] != 0 ? PomFacade.viewport[3] : th;
        int mvy = vy;
        if (vx != sentVpX || mvy != sentVpY || vw != sentVpW || vh != sentVpH) {
            PomBridge.pomRpeSetViewport(enc, vx, mvy, vw, vh, 0.0, 1.0);
            sentVpX = vx; sentVpY = mvy; sentVpW = vw; sentVpH = vh;
            PomHot.hit("vpSnd");
        }
        // scissor：GL 左下原点 → Metal 左上原点 y'=targetH-glY-glH，与 renderArea 求交；
        // disable → 全幅显式复位（同一 enc 内可能刚开过）
        int sx, sy, sw, sh;
        if (PomFacade.scissorEnabled) {
            sx = PomFacade.scissor[0];
            sw = PomFacade.scissor[2];
            sh = PomFacade.scissor[3];
            sy = PomFacade.scissor[1]; // GL 布局 fb：底向 y = 附件行号，恒等直传
            if (sx < 0) { sw += sx; sx = 0; }
            if (sy < 0) { sh += sy; sy = 0; }
            sw = Math.min(sw, tw - sx);
            sh = Math.min(sh, th - sy);
            // P2-R1：空 scissor = GL 零光栅化语义，Metal 无 0 尺寸 scissor
            // （w/h=0 触发校验断言=进程炸）→ 返 false 拒 draw（skip 计数）。
            if (sw <= 0 || sh <= 0) return false;
        } else {
            sx = 0; sy = 0; sw = tw; sh = th;
        }
        if (sx != sentScX || sy != sentScY || sw != sentScW || sh != sentScH) {
            PomBridge.pomRpeSetScissor(enc, sx, sy, sw, sh);
            sentScX = sx; sentScY = sy; sentScW = sw; sentScH = sh;
            PomHot.hit("scSnd");
        }
        int cull = PomFacade.cullEnabled ? PomMtl.CULL_BACK : PomMtl.CULL_NONE;
        if (cull != sentCull) {
            PomBridge.pomRpeSetCullMode(enc, cull);
            sentCull = cull; PomHot.hit("rastS");
        }
        if (sentWinding != PomMtl.WINDING_FRONT) {
            PomBridge.pomRpeSetFrontFacing(enc, PomMtl.WINDING_FRONT); // 恒 clockwise（Y flip 补偿）
            sentWinding = PomMtl.WINDING_FRONT; PomHot.hit("rastS");
        }
        // polygonOffset：GL(factor,units)→Metal(slopeScale=factor, bias=units)
        if (PomFacade.polyOffsetEnabled) {
            PomBridge.pomRpeSetDepthBias(enc, PomFacade.polyUnits, PomFacade.polyFactor, 0);
            sentDepthBias = true; PomHot.hit("rastS");
        } else if (sentDepthBias) {
            PomBridge.pomRpeSetDepthBias(enc, 0, 0, 0);
            sentDepthBias = false; PomHot.hit("rastS");
        }
        // constant blend factor 出现时补 setBlendColor（vanilla 无 _blendColor API，GL 默认黑）
        boolean hasConst = PomFacade.blendEnabled && (isConstFactor(PomFacade.srcRGBFactor)
                || isConstFactor(PomFacade.dstRGBFactor)
                || isConstFactor(PomFacade.srcAlphaFactor)
                || isConstFactor(PomFacade.dstAlphaFactor));
        if (hasConst && !sentBlendColor) {
            PomBridge.pomRpeSetBlendColor(enc, 0f, 0f, 0f, 0f);
            sentBlendColor = true; PomHot.hit("rastS");
        }
        return true;
    }

    private static boolean isConstFactor(int gl) {
        return gl == 32769 || gl == 32770 || gl == 32771 || gl == 32772;
    }

    /** 16 纹理单元下发（短路）：texId→handle 未物化发 0（=解绑，同 GL bindTexture(0)）。
     *  v/f 双侧同 index 下发（审计 B-1）：23 个 core vsh 顶点阶段 texelFetch 光照图，
     *  仅绑 fragment 侧会让 vertex 采样恒 nil（text/terrain/particle 全黑/隐形）。
     *  单元上限随 GL_MAX_TEXTURE_IMAGE_UNITS=16（P1e：Sampler12-15 可达）。 */
    private static void pushTextures(long enc) {
        // L2v2②：单位级 (texId, TEX_PARAMS_GEN) 全同 → 整槽跳过——
        // 常态下 14/16 空单元 + 2 不变单元，省 16×resolveTex+16×samplerFor
        // （SmpKey 每单元每批分配）。gen 由 texParam/dropTexParams 挂点维护。
        long tg = PomFacade.texParamsGen();
        for (int u = 0; u < PomFacade.MAX_TEX_UNITS; u++) {
            int texId = PomFacade.boundTex[u];
            if (texId == sentTexId[u] && tg == sentTexGen[u]) continue;
            PomTexture t = PomFacade.resolveTex(texId);
            if (t != sentTex[u]) { // C2：记录引用比对——released/未物化记录也唯一，
                long th = t != null && !t.released() ? t.handle() : 0; // 不会撞键
                PomBridge.pomRpeSetFragmentTexture(enc, u, th);
                PomBridge.pomRpeSetVertexTexture(enc, u, th);
                sentTex[u] = t; PomHot.hit("texBind"); // 帧级：纹理实际下发（批量化读数）
            }
            long smp = samplerFor(texId);
            if (smp != sentSmp[u]) {
                PomBridge.pomRpeSetFragmentSampler(enc, u, smp);
                PomBridge.pomRpeSetVertexSampler(enc, u, smp);
                sentSmp[u] = smp; PomHot.hit("smpSnd");
            }
            sentTexId[u] = texId; sentTexGen[u] = tg;
        }
    }

    /** texId→per-texture 参数影子→sampler 变体缓存（tex=0 槽位仍下发默认 sampler）。
     *  S/T/R 三地址模式独立下发（P1e：s≠t 组合不再塌缩）。
     *  lod clamp = GL_TEXTURE_BASE/MAX_LEVEL——图集只传 MAX_LEVEL+1 层，
     *  采到未上传的空层会黑/alpha=0 discard（远处地形纯黑的根因）。 */
    private static long samplerFor(int texId) {
        PomFacade.TexParams p = PomFacade.texParams(texId);
        // GL 语义：有效 lod clamp = [max(BASE_LEVEL,MIN_LOD), min(MAX_LEVEL,MAX_LOD)]
        return PomPipelineCache.sampler(p.min >> 8 & 0xFF, p.mag, p.min & 0xFF,
                p.addrS, p.addrT, p.addrR,
                Math.max(p.baseLevel, p.minLod), Math.min(p.maxLevel, p.maxLod),
                p.aniso, p.cmpMode, p.cmpFunc);
    }

    /**
     * _glBlitFrameBuffer（RenderTarget.copyDepthFrom 唯一调用面）：
     * mask 位选 color/depth，src=readFbo.color0/depth → dst=drawFbo 同附件。
     * render enc 与 blit enc 互斥——先 endEncoder，blit 后 enc 由下一 draw 懒开。
     */
    public static void blitFramebuffer(int sx0, int sy0, int sx1, int sy1,
                                       int dx0, int dy0, int dx1, int dy1,
                                       int mask, int filter) {
        PomStats.hit("blitFbo"); PomHot.hit("blitFb");
        if (PomBridge.state() != PomBridge.State.READY) return;
        if (ensureCommandBuffer() == 0) return;
        PomFramebuffer src = PomFacade.FBOS.lookup(PomFacade.readFbo);
        PomFramebuffer dst = PomFacade.FBOS.lookup(PomFacade.drawFbo);
        if (src == null || dst == null) { skip("blitFbo"); return; }
        // G2：DS 合并纹理的 depth copy 已覆盖 stencil 平面（Metal blit 不可拆面）；
        // 仅 stencil-only blit（1024 无 256）Metal 无法表达——计数留证。
        if ((mask & 1024) != 0 && (mask & 256) == 0) PomStats.hit("blitStencilOnly");
        if ((mask & 16384) == 0 && (mask & 256) == 0) { skip("blitMask"); return; }
        // R4：Metal blit 不支持缩放/翻向区域——尺寸差或负向 rect 计数后跳过
        // （旧行为：照常整拷，把错内容静默刷进 dst；唯一调用面 copyDepthFrom 恒全幅）。
        int sw = sx1 - sx0, sh = sy1 - sy0, dw = dx1 - dx0, dh = dy1 - dy0;
        if (sw != dw || sh != dh || sw <= 0 || sh <= 0) {
            PomStats.hit("blitScaled");
            return;
        }
        endEncoder();
        // I-33#2：GL 序=clear→blit。read/draw 两侧挂起 clear 必须先物化——
        // 否则 copyDepthFrom 的 blit 先于 clear 执行，下一次 draw 的
        // loadAction=clear 会把刚 blit 进来的内容抹掉（深度→1.0）。
        materializePending(PomFacade.readFbo);
        materializePending(PomFacade.drawFbo);
        // R4：blit 读 src 附件前，挂起的 staging→tex 上传必须先落地（同 draw 路径）。
        if (PomFacade.UPLOADS.pendingCount() > 0) PomFacade.UPLOADS.flush(cb);
        long b0 = PomHot.t();
        long blit = PomBridge.pomBlitBegin(cb);
        PomHot.te("blB", b0);
        if (blit == 0) { skip("blit"); return; }
        try {
            if ((mask & 16384) != 0) copyAttach(blit,
                    (int) src.colorTex(0), src.colorLevel(0), src.colorSlice(0),
                    (int) dst.colorTex(0), dst.colorLevel(0), dst.colorSlice(0),
                    sx0, sy0, dx0, dy0, sw, sh);
            if ((mask & 256) != 0) copyAttach(blit,
                    (int) src.depthTex(), src.depthLevel(), src.depthSlice(),
                    (int) dst.depthTex(), dst.depthLevel(), dst.depthSlice(),
                    sx0, sy0, dx0, dy0, sw, sh);
        } finally {
            PomBridge.pomEncEnd(blit);
        }
    }

    /**
     * GL blit rect 在各自 FBO 像素空间（左下原点）；附件按 GL 布局存储
     * （行号=GL y）→ Metal texel rect 恒等直传，clamp 到附件界（§C15 同款）。
     * 旧 sh0-(sy0+h) 换算系 top-down 假设双重翻转——全幅调用面下隐形。
     * G4：附件 level/slice 入档——rect/尺寸按附件级折算。
     */
    private static void copyAttach(long blit, int srcTexId, int srcLevel, int srcSlice,
                                   int dstTexId, int dstLevel, int dstSlice,
                                   int sx0, int sy0, int dx0, int dy0, int w, int h) {
        PomTexture s = PomFacade.resolveTex(srcTexId);
        PomTexture d = PomFacade.resolveTex(dstTexId);
        if (s == null || d == null || s.released() || d.released()) return;
        // M-4：blit copy 要求同格式（同尺寸已由调用面保证为同区域；纹理本身可不同尺寸）
        if (s.format() != d.format()) { PomStats.hit("blitMismatch"); return; }
        int sw0 = Math.max(1, s.width() >> srcLevel);
        int sh0 = Math.max(1, s.height() >> srcLevel);
        int dw0 = Math.max(1, d.width() >> dstLevel);
        int dh0 = Math.max(1, d.height() >> dstLevel);
        int msx = sx0, msy = sy0;
        int mdx = dx0, mdy = dy0;
        int cw = Math.min(w, Math.min(sw0 - msx, dw0 - mdx));
        int ch = Math.min(h, Math.min(sh0 - msy, dh0 - mdy));
        if (msx < 0 || msy < 0 || mdx < 0 || mdy < 0 || cw <= 0 || ch <= 0) {
            PomStats.hit("blitClip");
            return;
        }
        if (cw != w || ch != h) PomStats.hit("blitClip");
        long b0 = PomHot.t();
        PomBridge.pomBlitCopyTexToTex(blit, s.handle(), d.handle(),
                msx, msy, mdx, mdy, cw, ch, srcLevel, srcSlice, dstLevel, dstSlice);
        PomHot.te("blC", b0);
    }

    // ---- fan→triangle 索引展开（P1e；SPI_MAP §C#2）----
    // GL_TRIANGLE_FAN 在 Metal 无对应拓扑：读源索引序列 v[0..count-1]，展开为
    // (v0,v[k+1],v[k+2])×(count-2) 的 u32 三角索引写入本帧 scratch arena，
    // 复用同一 drawIndexed 下发（pipeline/vtxDesc/纹理状态完全不变，仅索引
    // 来源换成 arena 区段）。
    // arena 生命周期锚定 cb：cb 更替（onCommitted 后新帧懒开）即轮换新柄——
    // 帧内 bump 分配的区段互不重叠，同帧后写不会踩先编码 draw 的输入；
    // 跨帧不复用旧柄，杜绝覆写仍在飞的上一帧 draw 的索引。旧柄已被编码它的
    // cb 持有（command buffer 持有其命令引用的资源），Java retain 即放——
    // 同 I-11 orphan 释放序。
    private static long fanArena = 0;        // 本帧 arena MTLBuffer 句柄（0=未建）
    private static long fanArenaCb = 0;      // arena 归属的 cb 句柄（帧令牌）
    private static long fanArenaPtr = 0;     // contents() 缓存（shared storage CPU 直写）
    private static long fanArenaCap = 0;     // arena 字节容量（跨帧保留水位）
    private static long fanArenaOff = 0;     // 帧内 bump 游标（字节）
    private static boolean firstFanMarked = false;

    /**
     * 展开 fan draw 的索引 → arena 区段。
     * @param src 源 indexBuf（已物化）；glType=GL 索引类型（5123/5125）；
     *            srcOff=drawElements 的 indices 字节偏移；count=fan 顶点数（≥3）
     * @return 区段在 arena 内的字节偏移；-1=失败（调用方按 skip("fanbuf") 处理）
     */
    private static long expandFan(PomBuffer src, int glType, long srcOff, int count) {
        PomHot.hit("fanExp");                            // 已知 CPU 热点嫌疑（索引逐条 CPU 读）
        int elem = glType == 5123 ? 2 : 4;               // GL_UNSIGNED_SHORT / UNSIGNED_INT
        if (srcOff < 0 || srcOff + (long) count * elem > src.size()) {
            PomStats.hit("fanRange");                    // 越界读防住，不崩
            return -1;
        }
        long sp = PomBridge.pomBufContents(src.handle()); // shared storage → CPU 可读
        if (sp == 0) { PomStats.hit("fanPtr"); return -1; }
        long need = (long) (count - 2) * 12;             // (count-2) 三角 × 3 × u32
        if (fanArenaCb != cb) {                          // cb 更替=帧边界 → arena 轮换
            if (fanArena != 0) deferRelease(fanArena);
            fanArena = 0; fanArenaPtr = 0; fanArenaOff = 0;
            fanArenaCb = cb;
        } else if (fanArena != 0 && fanArenaOff + need > fanArenaCap) {
            // 帧内耗尽 → 倍增换柄（容量水位跨帧保留；旧柄本帧 draw 已引用→延迟）
            deferRelease(fanArena);
            fanArena = 0; fanArenaPtr = 0; fanArenaOff = 0;
            fanArenaCap *= 2;
        }
        if (fanArena == 0) {
            long cap = Math.max(need, fanArenaCap > 0 ? fanArenaCap : 16384);
            long h = PomBudget.allow(cap) ? PomBridge.pomBufCreate(PomBridge.device(), cap, 0) : 0; // 0=storageModeShared
            if (h == 0) { PomStats.hit("fanAlloc"); return -1; }
            PomStats.add("bufAlloc.fan", cap);
            long p = PomBridge.pomBufContents(h);
            if (p == 0) { PomBridge.pomRelease(h); PomStats.hit("fanPtr"); return -1; }
            fanArena = h; fanArenaPtr = p; fanArenaCap = cap;
        }
        long slice = fanArenaOff;
        long f0 = PomHot.t();
        int n = expandFanIndices(sp + srcOff, elem, count, fanArenaPtr + slice);
        PomHot.te("fanX", f0);
        PomHot.add("fanIdx", n);                         // 展开产出索引数——CPU 工作量量纲
        fanArenaOff += (long) n * 4;
        if (!firstFanMarked) {
            firstFanMarked = true;
            PomState.markKV("DRAW_FAN", "src=" + src.handle() + "/" + src.size()
                    + " off=" + srcOff + " n=" + count + " elem=" + elem
                    + " arena=" + fanArena + "+" + slice + " idx=" + n);
        }
        PomStats.hit("drawFan");
        return slice;
    }

    /**
     * fan 索引展开纯函数：srcIdx=源索引序列首址（已含字节偏移），count 个
     * elem(2|4) 字节索引 v[0..count-1] → dst 写 (v0,v[k+1],v[k+2])，
     * k∈[1,count-2]，恒 u32 输出（u16 源零扩展、u32 源原样搬位）。
     * @return 写入的索引数 = 3*(count-2)；count<3 返 0（调用方已先拦）
     */
    static int expandFanIndices(long srcIdx, int elem, int count, long dst) {
        int n = 0;
        if (count < 3) return 0;
        int v0 = readIdx(srcIdx, elem, 0);
        for (int k = 1; k <= count - 2; k++) {
            org.lwjgl.system.MemoryUtil.memPutInt(dst, v0);
            org.lwjgl.system.MemoryUtil.memPutInt(dst + 4, readIdx(srcIdx, elem, k));
            org.lwjgl.system.MemoryUtil.memPutInt(dst + 8, readIdx(srcIdx, elem, k + 1));
            dst += 12;
            n += 3;
        }
        return n;
    }

    /** 按元素宽读第 i 个索引值（u16 零扩展，u32 原样位——返回值承载位模式非符号值）。 */
    private static int readIdx(long base, int elem, int i) {
        long p = base + (long) i * elem;
        return elem == 2
                ? (org.lwjgl.system.MemoryUtil.memGetShort(p) & 0xFFFF)
                : org.lwjgl.system.MemoryUtil.memGetInt(p);
    }

    private static boolean firstSkipMarked = false;

    /** I-5 取证：ibuf/vbuf skip 的失败 id（去重，前 96 个）+ 记录在册状态。 */
    private static final java.util.Set<String> SKIP_IDS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void traceSkipId(String why, int id) {
        if (SKIP_IDS.size() >= 96 || !SKIP_IDS.add(why + ":" + id)) return;
        PomBuffer rec = PomFacade.BUFFERS.get(id);
        Long sz = PomFacade.bufSizes.get(id);
        com.pixelonmetal.PixelOnMetal.LOGGER.warn(
                "[pixelonmetal] POM_SKIP_{} id={} rec={} size={} vao={} fbo={}",
                why, id,
                rec == null ? "absent" : (rec.released() ? "released" : "live"),
                sz, PomFacade.boundVao, PomFacade.drawFbo);
    }

    private static void skip(String reason) {
        PomStats.hit("drawSkip." + reason);
        if (!firstSkipMarked) {
            firstSkipMarked = true;
            PomState.markKV("DRAW_SKIP_FIRST", reason);
        }
    }
}
