package com.pixelonmetal.facade;

import com.pixelonmetal.PomConfig;
import com.pixelonmetal.backend.PomBudget;
import com.pixelonmetal.backend.PomBuffer;
import com.pixelonmetal.backend.PomBufferRegistry;
import com.pixelonmetal.backend.PomFramebuffer;
import com.pixelonmetal.backend.PomFramebufferRegistry;
import com.pixelonmetal.backend.PomMtl;
import com.pixelonmetal.backend.PomTexture;
import com.pixelonmetal.backend.PomTextureRegistry;
import com.pixelonmetal.backend.PomUploadQueue;
import com.pixelonmetal.backend.PomVertexArray;
import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.diag.PomHot;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * facade 拦截壳的影子状态与假资源表（SPI_MAP B 表必需档）。
 * 共存期：真 GL 上下文仍在，但 facade 调用在此计数且不碰 GL。
 * 资源 id 为假 id（int 计数器）；FBO 走 PomFramebufferRegistry（含附件表）。
 * P1a：TEXTURES/BUFFERS 物化表（id→handle），与假 id 计数器同空间——
 * 未物化 id 查表得 null，走 P0 影子路径兜底。
 */
public final class PomFacade {
    private PomFacade() {}

    /**
     * 拦截生效判定（每个 handler 首行调用）：
     * backend=gl → false（mixin 本不会注入，双保险）；
     * keep 模式桥 FAILED → false（放行到真 GL = vanilla 兜底画面）；
     * noapi 模式恒 true（无上下文，放行即崩，宁可吞掉保黑屏）。
     */
    // ---- T1：渲染线程哨兵 ----
    // 壳吞掉 vanilla RenderSystem 线程断言后，worker 线程的 GL 调用会"成功"
    // 并改写影子（裸数组/HashMap 数据竞争）。标定线程=flipFrame 首次驶入
    // （恒渲染线程）；未标定前放行（桥早期），标定后跨线程调用按"非激活"
    // 拒传降级——keep 模式放行到真 GL 复现 vanilla 断言路径。
    private static volatile Thread glThread;

    /** PomPresentLoop.flipFrame 首行打点（恒渲染线程驶入）。 */
    public static void markRenderThread() {
        if (glThread == null) glThread = Thread.currentThread();
    }

    public static boolean onRenderThread() {
        Thread t = glThread;
        return t == null || Thread.currentThread() == t;
    }

    public static boolean active() {
        PomConfig c = PomConfig.current();
        if (!c.metalActive()) return false;
        // noapi：无 GL 上下文，宁可吞掉保黑屏也不放行到必崩的真 GL；
        // foreign 线程调用同吞（无可放行的 GL，放行即 IllegalStateException）。
        if (c.glContext() == PomConfig.GlContext.NOAPI) {
            if (!onRenderThread()) PomStats.hit("threadForeign");
            return true;
        }
        // keep：foreign 调用不吞——放行真 GL 复现 vanilla 断言/无上下文异常路径
        if (!onRenderThread()) { PomStats.hit("threadForeign"); return false; }
        return PomBridge.state() == PomBridge.State.READY
                && com.pixelonmetal.surface.PomSurface.layer() != 0;
    }

    // ---- 假 id 分配器 ----
    // I-5 命名空间隔离：facade id 统一从 0x40000000 起——facade 激活前的
    // 早窗阶段存在真 GL 上下文，第三方 mod（Flywheel 等）经真 GL 分配的
    // 低位 id 与其后 glDelete* 调用会被 mixin 拦进本表；低位碰撞会把
    // facade 记录误杀（真 GL 里各进程 id 唯一、delete 只杀己物）。
    // 高位基址使外来低位 id 在 BUFFERS/VAOS/TEXTURES/FBOS 恒 miss=无害。
    private static final AtomicInteger texIds = new AtomicInteger(0x42000000);
    private static final AtomicInteger bufIds = new AtomicInteger(0x40000000);
    private static final AtomicInteger vaoIds = new AtomicInteger(0x41000000);
    private static final AtomicInteger shaderIds = new AtomicInteger(0x43000000);
    private static final AtomicInteger programIds = new AtomicInteger(0x44000000);
    private static final AtomicInteger uniformIds = new AtomicInteger(0);
    private static final AtomicInteger samplerIds = new AtomicInteger(0x45000000);
    // 附件表 P1a 起真写入（color[8]/depth/stencil 存 PomTexture id；id0=screenTex seed）
    public static final PomFramebufferRegistry FBOS = new PomFramebufferRegistry();

    // ---- P1a 物化表与上传队列（句柄模型 §E1：Java 持有 Java 释放） ----
    public static final PomTextureRegistry TEXTURES = new PomTextureRegistry();
    public static final PomBufferRegistry BUFFERS = new PomBufferRegistry();
    public static final PomUploadQueue UPLOADS = new PomUploadQueue();

    public static int genTex() { return texIds.getAndIncrement(); }
    public static int genBuf() { return bufIds.getAndIncrement(); }
    public static int genVao() { return vaoIds.getAndIncrement(); }
    public static int genShader() { return shaderIds.getAndIncrement(); }
    public static int genProgram() {
        int id = programIds.getAndIncrement();
        // I-12 归属归因：createProgram 分配但可能永远不走 ShaderInstance.build
        // （raw-program mod 直调 ProgramManager）——记下创建者，drawSkip 时回查。
        PROG_OWNER.put(id, firstForeignFrame());
        return id;
    }
    private static final Map<Integer, String> PROG_OWNER =
            new java.util.concurrent.ConcurrentHashMap<>();
    public static String progOwner(int id) { return PROG_OWNER.get(id); }
    /** 栈帧第一个非 facade/lwjgl/mojang/vanilla 渲染层的类——program 的实际创建者。 */
    private static String firstForeignFrame() {
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            String c = e.getClassName();
            if (c.startsWith("java.") || c.startsWith("jdk.") || c.startsWith("com.pixelonmetal")
                    || c.startsWith("org.lwjgl") || c.startsWith("com.mojang.blaze3d")
                    || c.startsWith("net.minecraft.client.renderer")) continue;
            return c + "." + e.getMethodName();
        }
        return "?";
    }
    public static int genUniform() { return uniformIds.getAndIncrement(); }
    public static int genSampler() { return samplerIds.getAndIncrement(); }
    public static int genFbo() { return FBOS.allocate(); }
    public static void delFbo(int id) { FBOS.free(id); }

    // ---- 影子状态 ----
    /** 纹理单元上限=GL_MAX_TEXTURE_IMAGE_UNITS（Apple GL 报 16；Mojmap Sampler0..15）。
     *  P1e 由 12→16：mod/资源包声明 Sampler12-15 或 _activeTexture(TEXTURE12+) 不再丢绑定。 */
    public static final int MAX_TEX_UNITS = 16;
    public static volatile int activeTexture = 0;
    public static final int[] boundTex = new int[MAX_TEX_UNITS];
    public static volatile int boundVao = 0;
    public static final int[] boundBuf = new int[2]; // 0=ARRAY,1=ELEMENT_ARRAY
    public static volatile int readFbo = 0, drawFbo = 0;
    public static final int[] viewport = new int[4];
    public static final int[] scissor = new int[4];
    public static volatile int lastError = 0;
    // ---- P1b shader 影子 ----
    /** 当前 glUseProgram 的假 program id（→PomPrograms.BY_ID 解析）。 */
    public static volatile int currentProgram = 0;
    /** 当前活动 render encoder 句柄（P1c draw 路径才填；0=无——UBO flush 静默跳过）。 */
    public static volatile long currentEnc = 0L;

    // ---- P1c draw 影子 ----
    /** 本帧 MTLCommandBuffer（PomDrawEngine 懒开；0=未建）。 */
    public static volatile long currentCb = 0L;
    /** VAO 影子表（id→attrib/绑定快照；id0=默认 VAO，GL 语义同样存元素绑定）。 */
    public static final Map<Integer, PomVertexArray> VAOS = new ConcurrentHashMap<>();
    // ---- 光栅影子（GL 初值；短路语义由 vanilla tracker 保证，底层调用即真实翻转）----
    public static volatile boolean blendEnabled = false;
    public static volatile int srcRGBFactor = 1, dstRGBFactor = 0;      // GL_ONE/GL_ZERO
    public static volatile int srcAlphaFactor = 1, dstAlphaFactor = 0;
    public static volatile int blendEquation = 32774;                   // FUNC_ADD
    public static volatile boolean depthTestEnabled = false;
    public static volatile int depthFunc = 513;                          // GL_LESS
    public static volatile boolean depthMask = true;
    /** I-17：GL_COLOR_LOGIC_OP 状态影子（gui_text_highlight 的 OR_REVERSE 走此）。 */
    public static volatile boolean logicOpEnabled = false;
    public static volatile int logicOp = 0x1503;                          // GL_COPY 默认
    public static volatile boolean cullEnabled = false;
    public static volatile boolean scissorEnabled = false;
    public static volatile boolean polyOffsetEnabled = false;
    public static volatile float polyFactor = 0f, polyUnits = 0f;        // glPolygonOffset(factor,units)
    public static volatile boolean maskR = true, maskG = true, maskB = true, maskA = true;
    // ---- clear 影子（独立 glClear → 下一 pass loadAction 物化，§C12）----
    public static volatile float clearR = 0, clearG = 0, clearB = 0, clearA = 0;
    public static volatile double clearD = 1.0;
    public static volatile int clearS = 0;
    // 挂起 clear 的 per-FBO 表（mask+清屏值快照）已迁 PomDrawEngine.pendingClears

    /** 当前 VAO 影子（computeIfAbsent 与 GL「名字即对象」语义一致）。 */
    public static PomVertexArray vao() {
        PomHot.hit("vaoGet");
        return VAOS.computeIfAbsent(boundVao, PomVertexArray::new);
    }

    // ---- per-texture sampler 参数影子（GL 语义：参数随 texture 对象走）----
    public static final class TexParams {
        /** min<<8|mip（PomMtl.minFilterPacked 打包）；GL 默认 NEAREST_MIPMAP_LINEAR。 */
        public int min = PomMtl.minFilterPacked(9986);
        public int mag = PomMtl.SAMP_LINEAR;               // GL 默认 LINEAR
        public int addrS = PomMtl.ADDR_REPEAT;             // GL 默认 REPEAT
        public int addrT = PomMtl.ADDR_REPEAT;
        public int addrR = PomMtl.ADDR_REPEAT;             // WRAP_R（3D 纹理；vanilla 4 pname 外用面薄，影子照记）
        public int maxLevel = 1000;                        // GL_TEXTURE_MAX_LEVEL 默认 1000=满链
        public int baseLevel = 0;                          // GL_TEXTURE_BASE_LEVEL 默认 0
        public int minLod = -1000;                         // GL_TEXTURE_MIN_LOD 默认 -1000
        public int maxLod = 1000;                          // GL_TEXTURE_MAX_LOD 默认 1000——vanilla
                                                         // prepareImage 对单级纹理写 0（第二道 lod 钳）
        public int aniso = 1;                              // GL_TEXTURE_MAX_ANISOTROPY 默认 1
        public int cmpMode = 0;                            // GL_TEXTURE_COMPARE_MODE 默认 NONE
        public int cmpFunc = PomMtl.CMP_LEQUAL;            // GL_TEXTURE_COMPARE_FUNC 默认 LEQUAL
        // 缺口登记：GL_TEXTURE_LOD_BIAS（Metal sampler 无此字段）、
        // BORDER_COLOR（需 4-float 新 ABI）——PomHot 计数观察，有消费者再扩。
    }

    private static final Map<Integer, TexParams> TEX_PARAMS = new ConcurrentHashMap<>();
    /** texId=0 的共享空影子——只读路径专用（texParam 对 0 早退不写）。
     *  P2d：pushTextures 16 单元扫每空调用曾 new TexParams()——数千次/帧 GC  churn。 */
    private static final TexParams EMPTY_TEX_PARAMS = new TexParams();

    /** texId 的参数影子（0=共享空表，不落表/不分配）。 */
    public static TexParams texParams(int texId) {
        PomHot.hit("texPrm");
        return texId == 0 ? EMPTY_TEX_PARAMS
                : TEX_PARAMS.computeIfAbsent(texId, k -> new TexParams());
    }

    /**
     * _texParameter 写入：pname 10240=MAG/10241=MIN/10242=WRAP_S/10243=WRAP_T
     * /32882=WRAP_R。S/T/R 三槽独立影子（P1e：sampler ABI 三 addr 参数分别下发）。
     */
    /** L2v2②：texParams 写代际——pushTextures 单位级 sampler 影子键
     * （(texId,gen) 全同即跳过 resolveTex+samplerFor——后者每单元每批建
     *  SmpKey 分配是 chunk 批外围的最大 churn 面）。 */
    private static long TEX_PARAMS_GEN = 0;
    public static long texParamsGen() { return TEX_PARAMS_GEN; }

    /** GL 首错语义：lastError 已有挂起错（如 1285=OOM 影响 MainTarget
     *  回退链）时不得覆盖。 */
    private static void err(int e) { if (lastError == 0) lastError = e; }

    public static void texParam(int texId, int pname, int v) {
        if (texId == 0) return;
        TEX_PARAMS_GEN++;          // 未知 pname 过保守多触发一次重算，无妨
        TexParams p = texParams(texId);
        switch (pname) {
            case 10240 -> p.mag = PomMtl.minMagFilter(v);
            case 10241 -> p.min = PomMtl.minFilterPacked(v);
            case 10242 -> p.addrS = PomMtl.addressMode(v);
            case 10243 -> p.addrT = PomMtl.addressMode(v);
            case 32882 -> p.addrR = PomMtl.addressMode(v);
            case 33082 -> p.minLod = v;                    // GL_TEXTURE_MIN_LOD
            case 33083 -> p.maxLod = v;                    // GL_TEXTURE_MAX_LOD——vanilla prepareImage
                                                         // 写 0：即使 min filter 影子失守，lodMax=0 封死 mip
            case 33084 -> { if (v >= 0) p.baseLevel = v; else err(1280); }  // BASE_LEVEL<0=INVALID_VALUE
            case 33085 -> { if (v >= 0) p.maxLevel = v; else err(1280); }   // MAX_LEVEL——图集 mip 层靠它钳 lod
            // GL 错误语义：非法值 INVALID_VALUE/INVALID_ENUM 且不更新影子——
            // 不 clamp 不映射，计数留证+置 lastError（首错语义，不盖挂起错）。
            case 34046 -> { if (v >= 1 && v <= 16) p.aniso = v; else { PomHot.hit("txp.badAniso"); err(1280); } }
            case 34892 -> { if (v == 0 || v == 34894) p.cmpMode = v; else { PomHot.hit("txp.badCmpM"); err(1281); } }
            case 34893 -> { if (v >= 512 && v <= 519) p.cmpFunc = PomMtl.compareFunc(v);
                            else { PomHot.hit("txp.badCmpF"); err(1281); } }
            case 4100 -> PomHot.hit("txp.border");         // BORDER_COLOR：无 4f ABI，计数留证
            case 34049 -> PomHot.hit("txp.lodBias");       // LOD_BIAS：MTL 无字段，计数留证
            default -> { /* 其余：无 MTL 对应，吞 */ }
        }
    }

    /** 纹理删除时连影子一起摘（glDeleteTextures 路径）。 */
    public static void dropTexParams(int texId) {
        TEX_PARAMS.remove(texId); TEX_PARAMS_GEN++;
    }

    // ---- 资源元数据 ----
    /** texId → {w,h,glInternal,glType}（level0 texImage2D 时记）；
     *  惰性物化（resolveTex）靠格式字段补算 MTL 格式。 */
    public static final Map<Integer, int[]> texDims = new HashMap<>();
    public static final Map<Integer, ByteBuffer> mappedBufs = new HashMap<>(); // bufId → 假映射缓冲（unmap 时回传）
    /** 真 MTL contents 直写的 map（unmap 无需回传，只摘表）。 */
    public static final Set<Integer> mappedReal = new HashSet<>();
    public static final Map<Integer, Long> bufSizes = new HashMap<>();   // bufId → size（非地址）
    // _pixelStore 影子（上传 stride 计算用）
    public static volatile int unpackAlignment = 4;    // GL_UNPACK_ALIGNMENT(3317) 默认 4
    public static volatile int unpackRowLength = 0;    // GL_UNPACK_ROW_LENGTH(3314) 默认 0
    public static volatile int unpackSkipRows = 0;     // GL_UNPACK_SKIP_ROWS(3315)
    public static volatile int unpackSkipPixels = 0;   // GL_UNPACK_SKIP_PIXELS(3316)

    public static void bufferData(int buf, long size) {
        bufferData(buf, size, null);
    }

    /**
     * P1a buffer 物化：I-11 orphan 回写——新 handle 先 replace 进 BUFFERS
     * （boundBuf[slot]→id→record 解析即得新句柄），再释放旧 handle。
     * 数据非空时按 bufId 入队（UPLOADS→staging→BufToBuf，R4 保序；
     * flush 时按 id 解析——若随后 mapBuffer 再 orphan，数据落最新 handle）。
     * P1c：桥未 READY 也入队 pending——flush 只在有 cb 时跑（=桥已 READY），
     * resolveBuf 惰性补建 handle，pre-bridge 数据不再丢（mainRenderTarget 等
     * ctor 期 buffer 走此路径）。
     */
    public static void bufferData(int buf, long size, ByteBuffer data) {
        PomHot.hit("bufData");
        if (buf != 0) bufSizes.put(buf, size);
        boolean fresh = false;
        if (buf != 0 && size > 0 && PomBridge.state() == PomBridge.State.READY) {
            long h = PomBudget.allow(size) ? PomBridge.pomBufCreate(PomBridge.device(), size, 0) : 0;
            if (h != 0) { PomStats.add("bufAlloc.facade", size); BUFFERS.replace(new PomBuffer(buf, h, size)); fresh = true; }
        }
        if (buf != 0 && data != null && data.isDirect() && data.remaining() > 0) {
            ByteBuffer d = data.duplicate();
            d.limit(d.position() + (int) Math.min(d.remaining(), Math.max(size, 0))); // 防越界：blit 校验 dst 长度
            if (d.hasRemaining()) {
                // 新 orphan handle 无 GPU 引用——shared 直写即有序（commit 前 CPU 写
                // 对在 cb 后编码的 draw 天然可见），免 staging blit 中转。
                // 直写许可只在「本调用刚建出新柄」时成立：create 失败/桥前时
                // rec 是旧柄（仍被在飞 cb 引用）→ 走队列（blit 落新 cb 天然后于
                // 在飞读序）而非直写（P2 审计 M 缺口 3 修复）。
                PomBuffer rec = BUFFERS.get(buf);
                if (fresh && rec != null && rec.handle() != 0 && !rec.released()) {
                    PomBridge.pomBufUpload(rec.handle(), MemoryUtil.memAddress(d),
                            d.remaining(), 0);
                } else {
                    UPLOADS.enqueueBuf(buf, 0, d);
                }
            }
        }
        PomStats.hit("bufferData");
    }

    /**
     * P1a mapBuffer 物化：WRITE_ONLY=invalidate → orphan 新 handle（I-11 序），
     * 返 contents() 直写 ByteBuffer（shared storage，unmap 无需回刷）。
     * 未物化/桥未 READY 返 null → 调用方走 allocateDirect 假映射兜底。
     */
    public static ByteBuffer mapBuffer(int buf) {
        PomBuffer rec = resolveBuf(buf); // 惰性补票：桥前 bufferData + 桥后 map 不丢数据
        if (rec == null || rec.handle() == 0
                || PomBridge.state() != PomBridge.State.READY) return null;
        long h = PomBudget.allow(Math.max(4, rec.size())) ? PomBridge.pomBufCreate(PomBridge.device(), Math.max(4, rec.size()), 0) : 0;
        if (h == 0) return null;
        PomStats.add("bufAlloc.facadeMap", Math.max(4, rec.size()));
        BUFFERS.replace(new PomBuffer(buf, h, rec.size()));
        long ptr = PomBridge.pomBufContents(h);
        if (ptr == 0) return null;
        // native 字节序——调用方 putShort/putInt 按 buffer order 写，
        // BE 会让索引数据反序（GL map 返回的 LWJGL buffer 是 native order）。
        return MemoryUtil.memByteBuffer(ptr,
                (int) Math.max(4, Math.min(rec.size(), Integer.MAX_VALUE)))
                .order(java.nio.ByteOrder.nativeOrder());
    }

    /**
     * P1a 纹理物化（新名路径）：pomTexCreate 真建 + TEXTURES 登记，返 GL 名空间 id。
     * 桥 UNREADY/FAILED/创建失败返 -1——调用方落假 id 兜底（与 genTex 假表并存）。
     * fmt = MTLPixelFormat raw；usage 恒 5（shaderRead|renderTarget）。
     */
    public static int texCreate(int w, int h, int fmt, int mips) {
        if (PomBridge.state() != PomBridge.State.READY) return -1;
        // G2：DS 合并格式——无 mip（Metal DS 校验）+ pixelFormatView（深度 view 后路）
        int usage = fmt == 260 ? 21 : 5, lv = fmt == 260 ? 1 : Math.max(1, mips);
        long est = (long) w * h * 16 / 3; // level0×4Bpp + mip链≈+1/3
        long handle = PomBudget.allow(est) ? PomBridge.pomTexCreate(PomBridge.device(), fmt,
                Math.max(1, w), Math.max(1, h), lv, 1, usage, 1) : 0;
        if (handle == 0) {
            lastError = 1285; // GL_OUT_OF_MEMORY——vanilla egs.b 靠它触发 854x480 回退
            return -1;
        }
        int id = genTex();
        TEXTURES.register(new PomTexture(id, handle, w, h, fmt, Math.max(1, mips)));
        return id;
    }

    /**
     * P1a 纹理物化（既有 GL 名路径，_texImage2D level==0 用）：
     * MTLTexture 建到既有 id 名下；重复定义走 replace（先写回再释放，同 I-11 序）。
     * mip 链按 w/h 满链建（atlas 逐 level texImage 上传需要各级存在）。
     */
    public static boolean materializeTex(int glId, int w, int h, int glInternal, int glType) {
        if (glId == 0 || PomBridge.state() != PomBridge.State.READY) return false;
        int fmt = glToMtlFormat(glInternal, glType);
        // G2：DS 合并格式——单 level + pixelFormatView（同 texCreate 口径）
        int usage = fmt == 260 ? 21 : 5;
        // I-26（vanilla-parity）：GL 纹理实体只有 texImage 分配过的层——vanilla
        // prepareImage 先写 MAX_LEVEL 再 texImage，物化时影子已就位；钳链长
        // ≤maxLevel+1：GUI 纹理（MAX_LEVEL=0）只得单级实体，满链未初始化显存是
        // Metal 独有的垃圾采样面（sampler 影子失守时 lod>0 可达——离线复现已证实
        // 输出非确定性残影色）。无影子（mod 直调 GL）按 GL 默认 MAX_LEVEL=1000
        // 保持满链，不损 level>0 上传能力。
        TexParams tp = TEX_PARAMS.get(glId);
        int maxLvl = tp != null ? tp.maxLevel : 1000;
        int full = 1 + (31 - Integer.numberOfLeadingZeros(Math.max(1, Math.max(w, h))));
        int mips = fmt == 260 ? 1
                : Math.min(full, Math.min(Math.max(0, maxLvl), 31) + 1);
        long est = (long) w * h * 16 / 3; // level0×4Bpp + mip链≈+1/3
        long handle = PomBudget.allow(est) ? PomBridge.pomTexCreate(PomBridge.device(), fmt,
                Math.max(1, w), Math.max(1, h), mips, 1, usage, 1) : 0;
        if (handle == 0) {
            lastError = 1285; // GL_OUT_OF_MEMORY——vanilla egs.b 回退链触发条件
            return false;
        }
        // I-29（Asahi §4）：LUMINANCE/ALPHA 族 GL 通道复制语义——r8/rg8 裸采样
        // 得 (l,0,0,1)/(l,a,0,1)，GL 期望 (l,l,l,1)/(l,l,l,a)/(0,0,0,a)。
        // 同格式 swizzle view 共享存储：上传/附件照走 view handle，base 即释
        // （view 自持 storage；同格式 view 无需 pixelFormatView usage）。
        long view = swizzleViewFor(glInternal, handle, fmt);
        if (view != 0) { PomBridge.pomRelease(handle); handle = view; }
        TEXTURES.replace(new PomTexture(glId, handle, w, h, fmt, mips));
        TEX_PARAMS_GEN++;   // L2v2②：同 id 换记录不经 texParam——pushTextures
        return true;        //  单位级 (texId,gen) 影子靠此代际识破新记录
    }

    /**
     * I-29：LUMINANCE/ALPHA 内部格式 → MTLTextureSwizzle 通道映射。
     * raw 值：zero=0 one=1 red=2 green=3 blue=4 alpha=5；RED/R8 无需 view（GL
     * 语义本就 (r,0,0,1)，与 Metal 直读一致）。
     */
    private static long swizzleViewFor(int glInternal, long handle, int fmt) {
        int r, g, b, a;
        switch (glInternal) {
            case 6409 -> { r = 2; g = 2; b = 2; a = 1; }   // LUMINANCE → (l,l,l,1)
            case 6410 -> { r = 2; g = 2; b = 2; a = 3; }   // LUMINANCE_ALPHA → (l,l,l,a)
            case 6406 -> { r = 0; g = 0; b = 0; a = 2; }   // ALPHA → (0,0,0,a)
            default -> { return 0; }
        }
        return PomBridge.pomTexCreateView(handle, fmt, r, g, b, a);
    }

    /**
     * texSubImage2D / texImage2D(pixels) 入队（R4 staging-blit 保序）：
     * 裸 ptr 按 pixelStore 影子换算行距，拷出归 UPLOADS 自持；
     * 无影子记录时静默丢弃（P0 影子路径）。
     * P1c：纹理未物化（桥未 READY 期 texImage）也入队——flush 只在有 cb 时跑，
     * resolveTex 惰性补建；bpp 校验退化为 texDims 格式推 MTL bpp。
     */
    public static void enqueueTexUpload(int texId, int level, int x, int y,
                                        int w, int h, int format, int type, long ptr) {
        PomHot.hit("upTex");
        if (ptr == 0 || w <= 0 || h <= 0) return;
        PomTexture dst = TEXTURES.get(texId);
        int dstBpp, dstMtl;
        if (dst != null) {
            dstMtl = dst.format();
        } else {
            int[] d = texDims.get(texId);
            if (d == null || d.length < 4) return; // 连尺寸影子都没记——真未知纹理
            dstMtl = glToMtlFormat(d[2], d[3]);
        }
        dstBpp = mtlFormatBytes(dstMtl);
        int bpp = glFormatBytes(format, type);
        // I-h 防护：src bpp 与目的纹素字节必须一致（Metal sourceBytesPerRow 硬性校验；
        // RGB(3bpp)→rgba8 这类扩展路径记 P1e，不匹配时拒传不崩）。
        if (bpp != dstBpp) { PomStats.hit("uploadReject"); return; }
        // R3：canonical 语义类校验——同字节数≠同义。
        // BGRA→rgba8 字节数相等但通道换序；DEPTH_STENCIL packed→depth32
        // 是整数打包位 vs IEEE float；UINT depth→float 位级垃圾。
        if (glCanonicalFormat(format, type) != mtlCanonical(dstMtl)) {
            PomStats.hit("uploadFmtSem");  // 归因细分
            PomStats.hit("uploadReject");  // 总拒传计数口径不变（测试/脚本基线）
            return;
        }
        // P2-R1/M3：跨 JNI 先验——pixelStore 影子负值钳 0（GL 非法输入也拒；
        // skip*<0 → srcOff<0 → memByteBuffer 前移 OOB 读），rowLength∈(0,w) 非法。
        int rl = Math.max(0, unpackRowLength);
        int skipR = Math.max(0, unpackSkipRows), skipP = Math.max(0, unpackSkipPixels);
        if (rl > 0 && rl < w) { PomStats.hit("uploadReject"); return; }
        // dst 区域对界：x/y/level 与目标 (w>>level, h>>level, mipCap) 比较——
        // Metal copy 越界是校验炸进程而非报错。
        int mipCap, dw, dh;
        if (dst != null) {
            mipCap = dst.mipLevels();
            dw = Math.max(1, dst.width() >> level); dh = Math.max(1, dst.height() >> level);
        } else {
            int[] d = texDims.get(texId);
            TexParams tp = TEX_PARAMS.get(texId);
            int maxLvl = tp != null ? tp.maxLevel : 1000;
            mipCap = Math.min(1 + (31 - Integer.numberOfLeadingZeros(
                    Math.max(1, Math.max(d[0], d[1])))),
                    Math.min(Math.max(0, maxLvl), 31) + 1);
            dw = Math.max(1, d[0] >> level); dh = Math.max(1, d[1] >> level);
        }
        if (level < 0 || level >= mipCap || x < 0 || y < 0
                || x + w > dw || y + h > dh) { PomStats.hit("uploadReject"); return; }
        int px = rl > 0 ? rl : w;
        int rowBytes = align(px * bpp, Math.max(1, unpackAlignment));
        long srcOff = (long) skipR * rowBytes + (long) skipP * bpp;
        long need = srcOff + (long) (h - 1) * rowBytes + (long) w * bpp;
        if (need <= 0 || need > Integer.MAX_VALUE) { PomStats.hit("uploadReject"); return; }
        ByteBuffer src = MemoryUtil.memByteBuffer(ptr + srcOff, (int) (need - srcOff));
        UPLOADS.enqueueTex(texId, level, x, y, w, h, src, rowBytes);
    }

    /**
     * P1a FBO 附件写入：attachment→color[i]/depth/stencil 槽（存 PomTexture id）。
     * fbo 实参 = 目标槽解析后的 FBO id（调用方按 target 选 readFbo/drawFbo）；
     * color0 决定 FBO 尺寸（按附件 level 折算纹理宽高）。G4：level/slice 入档。
     */
    public static void fboAttachTexture(int fbo, int attachment, int texId, int level, int slice) {
        if (fbo == 0) return;  // FBO0=常驻 screenTex，GL 里 attach 到默认 FBO 本就非法
        PomFramebuffer fb = FBOS.lookup(fbo);
        if (fb == null) return;
        if (attachment >= 36064 && attachment < 36064 + 8) {          // COLOR_ATTACHMENT0..7
            fb.setColor(attachment - 36064, texId, level, slice);
            if (attachment == 36064) {                                // color0 决定 FBO 尺寸
                PomTexture t = resolveTex(texId); // 惰性补票——桥前 attach 也要拿到尺寸
                if (t != null) fb.setSize(                          // G4：按附件 level 折算
                        Math.max(1, t.width() >> level), Math.max(1, t.height() >> level));
            }
        } else if (attachment == 36096) {                             // DEPTH_ATTACHMENT
            fb.setDepth(texId, level, slice);
        } else if (attachment == 36128) {                             // STENCIL_ATTACHMENT
            fb.setStencil(texId, level, slice);
        } else if (attachment == 33306) {                             // DEPTH_STENCIL_ATTACHMENT
            fb.setDepth(texId, level, slice);
            fb.setStencil(texId, level, slice);
        }
        PomDrawEngine.onFboAttach(fbo); // 附件落进在飞 pass → draw 时重开物化
        PomStats.hit("fboAttach"); PomHot.hit("fboAtt");
    }

    /**
     * P1c 惰性物化：texId→handle，未物化时按 texDims 补建。
     * 桥 READY 前建的纹理（mainRenderTarget color/depth 在 Minecraft ctor 里
     * texImage2D——那时 bridge 未 init）在首个消费者（draw 附件解析/上传 flush）
     * 处补票。无记录/桥未 READY → null（调用方按 skip 处理）。
     */
    public static PomTexture resolveTex(int texId) {
        PomHot.hit("resolveTex");
        if (texId == 0) return null;
        PomTexture t = TEXTURES.get(texId);
        if (t != null && !t.released()) return t;
        int[] d = texDims.get(texId);
        if (d == null || d.length < 4
                || PomBridge.state() != PomBridge.State.READY) return null;
        return materializeTex(texId, d[0], d[1], d[2], d[3]) ? TEXTURES.get(texId) : null;
    }

    /** buffer 惰性物化（同 resolveTex：桥前 bufferData 的影子补票）。 */
    public static PomBuffer resolveBuf(int bufId) {
        PomHot.hit("resolveBuf");
        if (bufId == 0) return null;
        PomBuffer b = BUFFERS.get(bufId);
        if (b != null && !b.released()) return b;
        Long size = bufSizes.get(bufId);
        if (size == null || size <= 0
                || PomBridge.state() != PomBridge.State.READY) return null;
        long h = PomBudget.allow(size) ? PomBridge.pomBufCreate(PomBridge.device(), size, 0) : 0;
        if (h == 0) return null;
        PomStats.add("bufAlloc.facadeLazy", size);
        BUFFERS.replace(new PomBuffer(bufId, h, size));
        return BUFFERS.get(bufId);
    }

    /** GL internal→MTLPixelFormat raw（P1a 必需档面；FBO color 统一 rgba8Unorm=70，§4.11）。
     *  P2-C1b：DEPTH_STENCIL 降级 depth32Float——stencil 附件无 pass 物化通道
     * （无 pomPassSetStencil），半接线的 depth32Float_stencil8 会让 depth 附件
     * 触发 Metal 校验规则（DS 格式要求同纹理 stencil 附件）=进程炸；降级后
     * stencil 语义静默丢弃（此前也从无 stencil 物化，行为零回归）。 */
    static int glToMtlFormat(int internal, int type) {
        // G2：DS 系 → 260——pomPassSetStencil 已接线（pass 双挂+pendingClear.s），
        // 旧 C1 降级(depth32)取消；创建侧 mips=1+usage|pixelFormatView 兜底。
        if (internal == 34041 || internal == 35056 || internal == 36013) {
            return 260;
        }
        return switch (internal) {
            case 6402, 33189, 33190, 33191, 36012 -> 252;   // DEPTH_COMPONENT* → depth32Float
            case 33319, 33320, 33323 -> 30;                // RG/RG8 → rg8Unorm
            case 6410 -> 30;                               // LUMINANCE_ALPHA → rg8Unorm（2B）
            case 6403, 33322, 33325, 33326, 6406, 6409 -> 10; // RED/R8/ALPHA/LUMINANCE → r8Unorm（1B）
            case 32993 -> 80;                              // BGRA → bgra8Unorm
            default -> 70;                                 // RGBA/RGBA8/RGB 等 → rgba8Unorm
        };
    }

    // ---- R3：canonical 字节语义类（bpp 相等≠语义相等）----
    // 同类才可裸字节直传；异类（BGRA↔RGBA 换序 / packed DS↔float depth /
    // uint depth↔float / integer↔unorm）拒传计数，杜绝静默错值。
    static final int CANON_R8 = 1, CANON_RG8 = 2, CANON_RGBA8 = 3,
            CANON_BGRA8 = 4, CANON_DEPTH_F = 5, CANON_DEPTH_U = 6,
            CANON_DS_PACKED = 7, CANON_INT = 8, CANON_OTHER = 9;

    /** GL 上传侧 (format,type)→canonical 类。 */
    static int glCanonicalFormat(int format, int type) {
        if (type == 5130 || format == 34041 || format == 35056) return CANON_DS_PACKED;
        return switch (format) {
            case 32993 -> CANON_BGRA8;                         // BGRA (0x80E1)
            case 6407, 32992 -> CANON_OTHER;                   // RGB/BGR——3B 无对端类
            case 33319, 6410 -> CANON_RG8;                     // RG / LUMINANCE_ALPHA
            case 6403, 6406, 6409 -> CANON_R8;                 // RED / ALPHA / LUMINANCE
            case 6402, 36012 ->                                // DEPTH_COMPONENT*
                    type == 5126 ? CANON_DEPTH_F : CANON_DEPTH_U;
            // *_INTEGER 族（R/RG/RGB/BGR/RGBA/BGRA integer）——integer≠unorm 语义异类
            case 33329, 33324, 36248, 36249, 36250, 36251 -> CANON_INT;
            default -> type == 33639 ? CANON_BGRA8             // UINT_8_8_8_8_REV=ABGR 打包≈BGRA 序
                    : CANON_RGBA8;                             // RGBA/RGBA8/UBYTE/UINT/8_8_8_8 族
        };
    }

    /** MTLPixelFormat raw→canonical 类（上传语义等价表）。 */
    static int mtlCanonical(int mtl) {
        return switch (mtl) {
            case 10 -> CANON_R8;           // r8Unorm
            case 30 -> CANON_RG8;          // rg8Unorm
            case 70 -> CANON_RGBA8;        // rgba8Unorm
            case 80 -> CANON_BGRA8;        // bgra8Unorm
            case 252 -> CANON_DEPTH_F;     // depth32Float
            case 260 -> CANON_DS_PACKED;   // depth32Float_stencil8
            default -> CANON_OTHER;
        };
    }

    /** GL format/type→每像素字节（上传行距换算；type 5126=FLOAT、5123=USHORT、5125/5130=打包 4B）。
     *  public：mixin 侧 readback 尺寸换算复用（P2-M2）。 */
    public static int glFormatBytes(int format, int type) {
        if (type == 5125 || type == 5130) return 4;        // UNSIGNED_INT / UINT_24_8 打包
        int ch = switch (format) {
            case 6403, 6406, 6409, 6402 -> 1;              // RED/ALPHA/LUMINANCE/DEPTH
            case 33319, 6410 -> 2;                         // RG/LUMINANCE_ALPHA
            case 6407, 32992 -> 3;                         // RGB/BGR
            default -> 4;                                  // RGBA/BGRA/DEPTH_STENCIL
        };
        return ch * (type == 5126 ? 4 : type == 5123 ? 2 : 1);
    }

    /** MTLPixelFormat raw→每纹素字节（与 glFormatBytes 口径用于上传 bpp 一致性校验）。 */
    public static int mtlFormatBytes(int mtl) {
        return switch (mtl) {
            case 10 -> 1;      // r8Unorm
            case 30 -> 2;      // rg8Unorm
            case 70, 80 -> 4;  // rgba8Unorm / bgra8Unorm
            case 252 -> 4;     // depth32Float
            case 260 -> 5;     // depth32Float_stencil8（上传走专用路径，此处仅校验用）
            default -> 4;
        };
    }

    private static int align(int v, int a) { return (v + a - 1) / a * a; }

    /** _readPixels/_getTexImage：目标裸地址清零（截图/下载安全返回）。 */
    public static void zeroReadback(long ptr, long size) {
        if (ptr != 0 && size > 0) MemoryUtil.memSet(ptr, 0, size);
        PomStats.hit("readback");
    }

    /**
     * P2-M4 真读回（雾色/截图/NativeImage.downloadTexture 依赖）：
     * pomTexReadback 的 GPU blit→shared buf→wait 已物化（恒读整个 level）；
     * 本侧做区域裁剪 + 行序翻转（dst 紧凑 w*bpp 行距；源 buf 行距 64B 对齐）。
     * @param texW   该 level 的纹理全宽（源 buf 按全宽行距排布，裁剪据此）
     * @param texH   该 level 的纹理全高——GL 底向原点翻转以全幅为基准
     * @param flipY  GL 原点语义：输出第 r 行取纹理 (texH-1-y-r) 行（readPixels 用；
     *               getTexImage 按存储序直读传 false）。
     */
    public static boolean readbackTex(long texHandle, int level, int x, int y,
                                      int w, int h, int bpp, int texW, int texH,
                                      long dstPtr, boolean flipY) {
        return readbackTex(texHandle, level, x, y, w, h, bpp, texW, texH,
                dstPtr, flipY, bpp, false);
    }

    /**
     * R9 带格式转换的读回：srcBpp=源纹理每纹素字节；swapRB=存储序与请求序
     * 不一致（BGRA↔RGBA）时逐像素 R/B 对换。srcBpp=4→dstBpp=3 支持
     * RGB/BGR 打包（通道序映射含 swap 语义）。其余异构（4→1/浮点异型）
     * 拒传——调用方零填充兜底并计 readbackFmt。
     */
    public static boolean readbackTex(long texHandle, int level, int x, int y,
                                      int w, int h, int bpp, int texW, int texH,
                                      long dstPtr, boolean flipY,
                                      int srcBpp, boolean swapRB) {
        if (texHandle == 0 || dstPtr == 0 || w <= 0 || h <= 0 || bpp <= 0
                || srcBpp <= 0) return false;
        long buf = PomBridge.pomTexReadback(PomDrawEngine.queue(), texHandle, level);
        if (buf == 0) return false;
        try {
            long base = PomBridge.pomBufContents(buf);
            if (base == 0) return false;
            long srcRowBytes = ((long) texW * srcBpp + 63) & ~63L;
            for (int r = 0; r < h; r++) {
                int sr = flipY ? (texH - 1 - y - r) : (y + r);
                long s = base + (long) sr * srcRowBytes + (long) x * srcBpp;
                long d = dstPtr + (long) r * w * bpp;
                if (srcBpp == bpp && !swapRB) {
                    MemoryUtil.memCopy(s, d, (long) w * bpp);
                } else if (srcBpp == 4 && bpp == 4) {
                    for (int px = 0; px < w; px++) {   // R↔B
                        byte b0 = MemoryUtil.memGetByte(s + px * 4L);
                        MemoryUtil.memPutByte(d + px * 4L,
                                MemoryUtil.memGetByte(s + px * 4L + 2));
                        MemoryUtil.memPutByte(d + px * 4L + 1,
                                MemoryUtil.memGetByte(s + px * 4L + 1));
                        MemoryUtil.memPutByte(d + px * 4L + 2, b0);
                        MemoryUtil.memPutByte(d + px * 4L + 3,
                                MemoryUtil.memGetByte(s + px * 4L + 3));
                    }
                } else if (srcBpp == 4 && bpp == 3) {
                    for (int px = 0; px < w; px++) {   // BGRA→BGR / RGBA→RGB
                        byte b0 = MemoryUtil.memGetByte(s + px * 4L);
                        MemoryUtil.memPutByte(d + px * 3L,
                                MemoryUtil.memGetByte(s + px * 4L + 2));
                        MemoryUtil.memPutByte(d + px * 3L + 1,
                                MemoryUtil.memGetByte(s + px * 4L + 1));
                        MemoryUtil.memPutByte(d + px * 3L + 2, b0);
                    }
                } else {
                    PomStats.hit("readbackFmt");
                    return false;
                }
            }
            PomStats.hit("readbackTex");
            return true;
        } finally {
            PomBridge.pomRelease(buf);
        }
    }

    /**
     * R9 请求序判定：MTL 存储序 vs GL format——异序且 bpp 均 4 时需逐像素 R/B 换序。
     * MTL 80=bgra8Unorm / 70=rgba8Unorm；GL_RGBA=6408 / GL_BGRA=32993。
     * RGB/BGR（bpp 3）恒按换序打包返回 true 由 srcBpp/bpp 分支处理——
     * BGRA 存 →GL_BGR（32992）：不需换；→GL_RGB（6407）：需换。判定由调用方
     * 格式与存储序推出（BGRA 与 GL_BGR 同序；GL_RGB 需换序）。
     */
    public static boolean readbackSwapRB(int mtlFmt, int glFormat) {
        boolean srcBgra = mtlFmt == 80;
        boolean srcRgba = mtlFmt == 70;
        if (!srcBgra && !srcRgba) return false;
        return switch (glFormat) {
            case 6408 -> srcBgra;              // GL_RGBA
            case 32993 -> srcRgba;             // GL_BGRA
            case 6407 -> srcBgra;              // GL_RGB
            case 32992 -> srcRgba;             // GL_BGR
            default -> false;
        };
    }

    /** _getInteger 按 pname 给可信值（3379=MAX_TEXTURE_SIZE 等）。 */
    public static int getInteger(int pname) {
        PomStats.hit("getInteger");
        return switch (pname) {
            case 3379, 34076, 34024 -> 16384; // MAX_TEXTURE_SIZE/MAX_CUBE_MAP/MAX_3D
            case 34047 -> 16;                 // GL_MAX_TEXTURE_MAX_ANISOTROPY——与 sampler 钳位宣称对称
            case 33001 -> 1048575;            // GL_MAX_ELEMENTS_INDICES（原误标 aniso；常见驱动上界）
            case 34930 -> MAX_TEX_UNITS;      // MAX_TEXTURE_IMAGE_UNITS=16（boundTex 同额）
            case 3386, 36347 -> viewport[0];  // MAX_VIEWPORT_DIMS 等：近似返 viewport[0]（非真实 GL 查询）
            case 33307 -> 4;                  // GL_MAJOR_VERSION——与 VERSION 字符串 "4.1" 一致
            case 33308 -> 1;                  // GL_MINOR_VERSION（原落 default 返 16 → "GL 16.x"）
            case 36006 -> drawFbo;            // FRAMEBUFFER_BINDING——真影子，原落 default 假报 16
            default -> 16;
        };
    }

    public static String getString(int pname) {
        PomStats.hit("getString");
        return switch (pname) {
            case 7936 -> "pixelonmetal";                       // VENDOR
            case 7937 -> "Metal (pixel-on-metal)";             // RENDERER
            case 7938 -> "4.1 Metal - pixel-on-metal";         // VERSION
            case 7939 -> "";                                   // EXTENSIONS
            case 35722 -> "4.10";                              // SHADING_LANGUAGE_VERSION——与 GL4.1 对
                                                               // 应的 GLSL 版（隐藏真 ctx 同款；Oculus
                                                               // StandardMacros 解析面，B1 阻塞修复）
            default -> "Metal";
        };
    }
}
