package com.pixelonmetal.backend;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.facade.PomStats;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * pipeline 四级缓存（SPI_MAP §E2a 七元组 key）：
 *   rps      = (vfn, ffn, blendDescPacked, vtxDescHandle, colorFmt, depthFmt, stencilFmt)
 *   vtxDesc  = 指纹（attribs+layouts FNV）→ retained MTLVertexDescriptor 句柄
 *   dss      = (cmp,wr) → MTLDepthStencilState（stencilPacked 恒 0——vanilla 无 stencil 调用面）
 *   sampler  = (min,mag,mip,sAddr,tAddr,rAddr) → MTLSamplerState（lodMin=0/lodMax=1000 恒；
 *              P1e 起 S/T/R 独立槽——GL WRAP_S≠WRAP_T 组合不再塌缩到 s）
 *
 * 句柄模型 §E1：Java 持有 Java 释放——缓存条目随进程生命周期存活（同 Stage lib 缓存），
 * 不逐帧释放；create 失败返 0 不缓存（下次重试），失败走 PomStats 计数。
 * 线程：仅渲染线程触达（vanilla draw 序列单线程）。
 */
public final class PomPipelineCache {
    private PomPipelineCache() {}

    /** pomRpsCreate 七元组 key（§E2a 定稿）+ logicOp 第八元——key-only 区分
     *  framebuffer-fetch 变体管线（GL 逻辑操作码语义在 ffn 变体里，native 不收）。 */
    public record RpsKey(long vfn, long ffn, long blendDescPacked, long vtxDesc,
                         int colorFmt, int depthFmt, int stencilFmt, int logicOp) {}

    /** pomSamplerCreate 十一元组 key（P1e：S/T/R 独立；P2：lod clamp+aniso/cmp 随纹理）。 */
    public record SmpKey(int min, int mag, int mip, int sAddr, int tAddr, int rAddr,
                         float lodMin, float lodMax, int aniso, int cmpMode, int cmpFunc) {}

    private static final Map<RpsKey, Long> RPS = new HashMap<>();
    private static final Map<Long, Long> VTX = new HashMap<>();      // fingerprint → vtxDesc handle
    private static final Map<Integer, Long> DSS = new HashMap<>();   // (cmp<<1)|wr → dss
    private static final Map<SmpKey, Long> SAMPLER = new HashMap<>(); // (min,mag,mip,s,t,r) → sampler

    /** vtxDesc attribs/layouts int[] 的 JNI 直喂缓冲（memAlloc 常驻，调用点不并发）。 */
    private static final IntBuffer DESC_BUF = MemoryUtil.memAllocInt(31 * 3 * 2);

    // ---- 热路径消分配（渲染线程独占，不同步）----
    /** vtxDesc 单槽 fp 缓存：顶点格式批内不变，命中免 Long 装箱。 */
    private static long lastVtxFp = Long.MIN_VALUE, lastVtxH = 0;
    /** rps MRU 查键：8 槽并行数组——命中零 record 分配（GUI 帧同管线重复万次级）。 */
    private static final int MRU_N = 8;
    private static final long[] MRU_L = new long[MRU_N * 4];   // vfn/ffn/blend/vtxDesc
    private static final int[] MRU_I = new int[MRU_N * 4];     // cFmt/dFmt/sFmt/logicOp
    private static final long[] MRU_H = new long[MRU_N];
    private static int mruFill = 0, mruNext = 0;

    /** rps 快查：MRU 命中直返；未命中走 rps(RpsKey) 并入槽。0=失败（不入槽）。 */
    public static long rpsFast(long vfn, long ffn, long blend, long vtxDesc,
                               int cf, int df, int sf, int lop) {
        for (int i = 0; i < mruFill; i++) {
            int l = i * 4;
            if (MRU_L[l] == vfn && MRU_L[l + 1] == ffn && MRU_L[l + 2] == blend
                    && MRU_L[l + 3] == vtxDesc && MRU_I[l] == cf && MRU_I[l + 1] == df
                    && MRU_I[l + 2] == sf && MRU_I[l + 3] == lop) {
                PomStats.hit("rps.mru");
                return MRU_H[i];
            }
        }
        long h = rps(new RpsKey(vfn, ffn, blend, vtxDesc, cf, df, sf, lop));
        if (h != 0) {
            int s = mruNext;
            mruNext = (mruNext + 1) & (MRU_N - 1);
            if (mruFill < MRU_N) mruFill++;
            int l = s * 4;
            MRU_L[l] = vfn; MRU_L[l + 1] = ffn; MRU_L[l + 2] = blend; MRU_L[l + 3] = vtxDesc;
            MRU_I[l] = cf; MRU_I[l + 1] = df; MRU_I[l + 2] = sf; MRU_I[l + 3] = lop;
            MRU_H[s] = h;
        }
        return h;
    }

    /**
     * vtxDesc 物化：fingerprint 命中直接返；未命中打包 int 三联喂 pomVtxDescCreate。
     * @return handle；桥未 READY/失败返 0
     */
    public static synchronized long vtxDesc(long fingerprint, int[] attribs, int[] layouts) {
        if (fingerprint == lastVtxFp) return lastVtxH;   // 单槽快道免装箱
        Long hit = VTX.get(fingerprint);
        if (hit != null) { lastVtxFp = fingerprint; lastVtxH = hit; return hit; }
        if (PomBridge.state() != PomBridge.State.READY) return 0;
        int attribCount = attribs.length / 3;
        int layoutCount = layouts.length / 3;
        DESC_BUF.clear();
        DESC_BUF.put(attribs).put(layouts).flip();
        // attribs 在头部、layouts 紧随其后——两段地址拼一次 JNI 调用
        long base = MemoryUtil.memAddress(DESC_BUF);
        long h = PomBridge.pomVtxDescCreate(attribCount, base,
                layoutCount, layoutCount > 0 ? base + (long) attribs.length * 4L : 0L);
        if (h != 0) {
            VTX.put(fingerprint, h);
            lastVtxFp = fingerprint; lastVtxH = h;
        } else PomStats.hit("vtxDescFail");
        return h;
    }

    // ---- G5：MTLBinaryArchive 生命周期（open@桥READY首帧，save@周期落盘）----
    private static long binArchive = 0;
    private static boolean archiveTried = false;
    private static int lastSavedRps = -1;
    private static int savedLogged = 0;
    private static final String ARCHIVE_PATH = "pom-cache/pom-rps.bin";

    /** PresentLoop 首次 READY 帧调用（幂等）。open 后所有 rps 自动记录产物。 */
    public static void archiveOpen() {
        if (archiveTried) return;
        long dev = PomBridge.device();
        if (dev == 0) return;   // 桥未 READY：不置 tried——下帧重试
        archiveTried = true;
        new java.io.File("pom-cache").mkdirs();
        // 绝对路径：Swift URL(fileURLWithPath:) 对相对路径的解析锚与
        // Java mkdirs 的 cwd 解析未必同锚——传绝对径消歧。
        String absPath = new java.io.File(ARCHIVE_PATH).getAbsolutePath();
        binArchive = PomBridge.pomBinArchiveOpen(dev, absPath);
        com.pixelonmetal.diag.PomState.markKV("BINARCHIVE",
                binArchive != 0 ? "open" : "fail:" + PomBridge.pomLastErrorMessage());
    }

    /** flipFrame 周期调用：RPS 数增长后每 600 帧序列化一次（崩溃容损≤600 帧产物）。
     *  rc=1 已落盘 / rc=2 空档（archive 对既有管线命中无新增——磁盘已覆盖，
     *  视同 saved 记 lastSavedRps 止重试）；rc=0 真失败。 */
    public static void archiveSaveTick(int frame) {
        if (binArchive == 0 || frame % 600 != 0 || RPS.size() == lastSavedRps) return;
        String absPath = new java.io.File(ARCHIVE_PATH).getAbsolutePath();
        long rc = PomBridge.pomBinArchiveSave(binArchive, absPath);
        if (rc == 1 || rc == 2) {
            lastSavedRps = RPS.size();
            if (rc == 2) PomStats.hit("binArcNoop");
            else if (savedLogged++ == 0) {
                com.pixelonmetal.diag.PomState.markKV("BINARCHIVE",
                        "save ok rps=" + lastSavedRps);
            }
        } else {
            PomStats.hit("binArcSave");
            // rc=0 真错误曾被静默吞（counter 不入 HB、错误槽无人读）——
            // 带错误槽首因直接上 mark，下次取证轮可判。
            com.pixelonmetal.diag.PomState.markKV("BINARCHIVE",
                    "save rc=0 err=" + PomBridge.pomLastErrorMessage());
        }
    }

    /** rps 物化：七元组 key 命中直返；未命中 pomRpsCreate。0=失败。 */
    public static long rps(RpsKey key) {
        Long hit = RPS.get(key);
        if (hit != null) return hit;
        if (PomBridge.state() != PomBridge.State.READY) return 0;
        long t0 = com.pixelonmetal.facade.PomStall.begin();
        long h = PomBridge.pomRpsCreate(PomBridge.device(), key.vfn(), key.ffn(),
                key.blendDescPacked(), key.vtxDesc(),
                key.colorFmt(), key.depthFmt(), key.stencilFmt());
        com.pixelonmetal.facade.PomStall.end(t0, "rps");
        if (h != 0) RPS.put(key, h);
        else PomStats.hit("rpsFail");
        return h;
    }

    /** dss 物化：cmp=MTLCompareFunction raw，wr=0/1；stencilPacked 恒 0。 */
    public static long dss(int cmp, int wr) {
        int key = (cmp << 1) | wr;
        Long hit = DSS.get(key);
        if (hit != null) return hit;
        if (PomBridge.state() != PomBridge.State.READY) return 0;
        long t0 = com.pixelonmetal.facade.PomStall.begin();
        long h = PomBridge.pomDssCreate(PomBridge.device(), cmp, wr, 0L);
        com.pixelonmetal.facade.PomStall.end(t0, "dss");
        if (h != 0) DSS.put(key, h);
        else PomStats.hit("dssFail");
        return h;
    }

    /** sampler 单槽 MRU：pushTextures 同单元连续重推同一 sampler——
     *  P2d：免去每调用 new SmpKey()（数千次/帧）。 */
    private static SmpKey lastSmpKey = null;
    private static long lastSmpH = 0;

    /** sampler 物化：key=(min,mag,mip,sAddr,tAddr,rAddr,lodMin,lodMax)；
     *  lod clamp 随纹理走——图集 MAX_LEVEL<满链时防止采到未上传的空层。 */
    public static long sampler(int min, int mag, int mip,
                               int sAddr, int tAddr, int rAddr,
                               float lodMin, float lodMax,
                               int aniso, int cmpMode, int cmpFunc) {
        SmpKey k = lastSmpKey;
        if (k != null && k.min() == min && k.mag() == mag && k.mip() == mip
                && k.sAddr() == sAddr && k.tAddr() == tAddr && k.rAddr() == rAddr
                && k.lodMin() == lodMin && k.lodMax() == lodMax
                && k.aniso() == aniso && k.cmpMode() == cmpMode && k.cmpFunc() == cmpFunc) {
            return lastSmpH;
        }
        SmpKey key = new SmpKey(min, mag, mip, sAddr, tAddr, rAddr, lodMin, lodMax,
                aniso, cmpMode, cmpFunc);
        Long hit = SAMPLER.get(key);
        if (hit != null) { lastSmpKey = key; lastSmpH = hit; return hit; }
        if (PomBridge.state() != PomBridge.State.READY) return 0;
        long h = PomBridge.pomSamplerCreate(PomBridge.device(), min, mag, mip,
                sAddr, tAddr, rAddr, lodMin, lodMax, aniso, cmpMode, cmpFunc);
        if (h != 0) { SAMPLER.put(key, h); lastSmpKey = key; lastSmpH = h; }
        else PomStats.hit("samplerFail");
        return h;
    }
}
