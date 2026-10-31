package com.pixelonmetal.bridge;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * JNI 桥：Java 17 → libpom.dylib（Swift 扁平 C ABI）。
 * JNI 符号命名唯一口径：Java_com_pixelonmetal_bridge_PomBridge_<camelCase>。
 *
 * dylib 定位顺序：
 *   -Dpom.natives.dir=<dir>（仅该目录，找不到即失败——测试/dev 覆写用）
 *   → jar 内 /natives/libpom.dylib 抽取到 tmpdir/pom-<pid>/
 *   → System.loadLibrary("pom") 兜底。
 *
 * 句柄模型（SPI_MAP §E1）：jlong = retain 的 ObjC 指针位，0 = null/失败；
 * Java 持有 Java 释放（pomRelease）。
 */
public final class PomBridge {

    public enum State { UNINIT, LOADING, READY, FAILED }

    private static volatile State state = State.UNINIT;
    private static volatile long device = 0L;

    private PomBridge() {}

    public static State state() { return state; }

    /** 自检 device 句柄；非 READY 时为 0。 */
    public static long device() { return device; }

    public static void checkReady() {
        if (state != State.READY) {
            // 不查 pomLastError：dylib 可能根本没加载，native 调用会抛 UnsatisfiedLinkError
            throw new PomNativeException("PomBridge not ready: " + state);
        }
    }

    /** @return true 当且仅当 dylib 加载且自检通过（pomCreateDevice != 0）。 */
    public static synchronized boolean init() {
        if (state == State.READY) return true;
        if (state == State.LOADING) return false;
        state = State.LOADING;
        try {
            String dir = System.getProperty("pom.natives.dir");
            if (dir != null) {
                Path lib = Path.of(dir, "libpom.dylib");
                if (!Files.isRegularFile(lib)) {
                    throw new UnsatisfiedLinkError("no libpom.dylib in " + dir);
                }
                System.load(lib.toAbsolutePath().toString());
            } else {
                loadFromResource();
            }
            // A5：-Dpom.mtldebug=1 → MTL_DEBUG_LAYER/MTL_SHADER_VALIDATION
            // （须在首 device 创建前注入；进程 env POM_MTL_DEBUG 亦可直通）
            if ("1".equals(System.getProperty("pom.mtldebug"))) pomEnableDebugEnv();
            // A6：gputrace 需 MTL_CAPTURE_ENABLED 先于 device 创建（P2b-cert-1 实证）
            if (Integer.getInteger("pom.gputrace", 0) > 0) pomEnableCaptureEnv();
            if ("1".equals(System.getProperty("pom.mtlhud"))) pomEnableHudEnv();
            device = pomCreateDevice();
            state = device != 0L ? State.READY : State.FAILED;
            if (state == State.READY) {
                com.pixelonmetal.diag.PomState.markKV("BRIDGE_OK", "device=" + device);
            } else {
                com.pixelonmetal.diag.PomState.markKV("FAILED",
                        "reason=selfcheck " + PomBridge.pomLastErrorMessage());
            }
        } catch (Throwable t) {
            state = State.FAILED;
            device = 0L;
            com.pixelonmetal.PixelOnMetal.LOGGER.error("[pixelonmetal] bridge load failed", t);
            com.pixelonmetal.diag.PomState.markKV("FAILED", "reason=load " + t);
        }
        return state == State.READY;
    }

    private static void loadFromResource() throws Exception {
        try (InputStream in = PomBridge.class.getResourceAsStream("/natives/libpom.dylib")) {
            if (in == null) {
                System.loadLibrary("pom");
                return;
            }
            Path dir = Path.of(System.getProperty("java.io.tmpdir"),
                    "pom-" + ProcessHandle.current().pid());
            Files.createDirectories(dir);
            Path lib = dir.resolve("libpom.dylib");
            Files.copy(in, lib, StandardCopyOption.REPLACE_EXISTING);
            lib.toFile().setExecutable(true);
            System.load(lib.toAbsolutePath().toString());
        }
    }

    // ---- device / queue / command buffer ----
    /** A5：须在 pomCreateDevice 之前调用（env 注入只在首 device 创建前生效）。 */
    public static native void pomEnableDebugEnv();
    public static native long pomCreateDevice();
    /** device 当前分配的 Metal 堆字节数（统一内存下计入进程 footprint）。
     *  内存形态探针（D33）：观测 Metal 侧驻留是否与 regs 脱钩。 */
    public static native long pomDeviceAllocatedSize(long dev);
    /** P2-M4 分配归因：buf/tex 存活字节 + 存活句柄数（other=total-buf-tex）。 */
    public static native long pomDiagBufBytes();
    public static native long pomDiagTexBytes();
    public static native long pomDiagHandles();
    public static native long pomCreateQueue(long dev);
    public static native long pomCmdBegin(long queue);
    /** commit 后句柄失效：native 侧即释放本模块 retain，
     *  后续以同句柄调 pomCmdStatus/pomPresent 等为野指针。 */
    public static native void pomCmdCommit(long cb);
    public static native int pomCmdStatus(long cb);
    /** A4：最近完成 cb 的 GPU 执行时长（Double.longBitsToDouble 还原 ms）。 */
    public static native long pomLastGpuMs();
    public static native long pomMaxGpuMs();
    /** A4：泛型 label 下发（buf/tex/rps/cb 句柄；返 0=已设）。 */
    public static native int pomSetLabel(long h, String s);
    /** A6：gputrace 使用前须在 pomCreateDevice 前调用（MTL_CAPTURE_ENABLED 注入）。 */
    public static native void pomEnableCaptureEnv();
    /** A6：Metal 性能 HUD 叠加（MTL_HUD_ENABLED），同须先于 device 创建。 */
    public static native void pomEnableHudEnv();
    /** A6：编程捕获 → .gputrace（Xcode 打开）；start 返 0=成功。 */
    public static native int pomCaptureStart(long dev, String path);
    public static native int pomCaptureStop();
    /** I-5：CB error 完成计数（error cb 的 present 被静默丢弃→屏幕定格假活）。 */
    public static native long pomCbErr();
    /** 最近一次 error 完成的 status+error 描述（首条冻结现场）。 */
    public static native String pomCbErrDesc();

    // ---- resources ----
    /** A3：storage 0=shared(CPU replace 可) 1=private(仅 GPU 路径) 2=memoryless。 */
    public static native long pomTexCreate(long dev, int fmt, int w, int h,
                                           int mipLevels, int samples, int usage,
                                           int storage);
    public static native void pomTexUploadRegion(long tex, int level,
                                                 int x, int y, int w, int h,
                                                 long ptr, int stride);
    /** luminance→rgba swizzle view（I-9：swR/swG/swB/swA = MTLTextureSwizzle 四通道 raw）。 */
    public static native long pomTexCreateView(long tex, int newFmt,
                                               int swR, int swG, int swB, int swA);
    public static native long pomBufCreate(long dev, long size, int options);
    public static native long pomBufContents(long buf);
    /** 直写 buf 内容（ptr→dst[offset,offset+size)；orphan 新 handle 未被在飞 cb 引用时安全。 */
    public static native void pomBufUpload(long buf, long ptr, long size, long offset);
    public static native void pomRelease(long h);

    // ---- error slot ----
    public static native int pomLastError();
    public static native String pomLastErrorMessage();

    // ---- surface / present ----
    /** mode: 0=替换 view.layer（Metal-only）；1=addSublayer（GL 共存期）。 */
    public static native long pomAttachLayer(long glfwWindow, int mode);
    /** presentMode: 0=vsync（displaySyncEnabled=true）；非 0=立即呈现。 */
    public static native void pomConfigureLayer(long layer, double w, double h, int presentMode);
    public static native void pomLayerSetDisplaySync(long layer, int on);
    public static native void pomLayerSetColorSpace(long layer, int which);
    /** nextDrawable 累计等待 ns（pres 分解：swap-chain 背压 vs 编码真活）。 */
    public static native long pomDrawableWaitNs();
    /** A7：minDurSec>0 → presentDrawable:afterMinimumDuration:（limitDisplayFPS
     *  最小帧时长等价物）；0=立即 present。 */
    public static native void pomPresent(long cb, long layer, long srcTex, long fence,
                                         double minDurSec);
    public static native void pomSetWatermark(int on);

    // ---- 自检通道：readback/dump ----
    /** 返回 staging buf 句柄；行布局 rowBytes=(w>>level*bpp+63)&~63，经 pomBufContents 读。
     *  必须传调用方自己的 queue——同队列提交保证在先的 clear/present cb 完成后执行（跨队列无序）。 */
    public static native long pomTexReadback(long queue, long tex, int level);
    /** 0=成功；仅支持 4bpp 格式（bgra8/rgba8 系）。同 queue 约束见上。 */
    public static native int pomDebugDumpTex(long queue, long tex, String path);
    /** P1c 诊断：最近一帧 present 的 drawable 纹理句柄（0=尚无）；用完须 pomRelease。 */
    public static native long pomLastDrawableTex();

    // ---- render pass / encoder（SPI_MAP §E2；load/store/prim 用 Metal raw enum）----
    public static native long pomPassDescCreate();
    /** G4：level/slice = FBO 附件表透传（mip 级/层附件）。 */
    public static native void pomPassSetColor(long pd, int index, long tex,
                                              int load, int store,
                                              int level, int slice,
                                              double r, double g, double b, double a);
    public static native void pomPassSetDepth(long pd, long tex,
                                              int load, int store, double clearDepth,
                                              int level, int slice);
    /** G2：stencil 附件（tex=0 → native 置 nil = 无附件）。 */
    public static native void pomPassSetStencil(long pd, long tex,
                                                int load, int store, int clearStencil,
                                                int level, int slice);
    public static native long pomRpeBegin(long cb, long pd);
    /** render/blit encoder 通用 endEncoding + release。 */
    public static native void pomEncEnd(long enc);
    public static native void pomRpeSetPipeline(long enc, long pipelineState);
    public static native void pomRpeSetDss(long enc, long depthStencilState);
    public static native void pomRpeSetVertexBuffer(long enc, int index, long buf, long offset);
    /** UBO>4KB 兜底（R6.5-3）；index 约定见 SPI_MAP §E2（UBO=29）。 */
    public static native void pomRpeSetFragmentBuffer(long enc, int index, long buf, long offset);
    /** vertex 侧纹理表（B1/R1：v/f 参数表独立，同 index 双侧 flush 合法）。 */
    public static native void pomRpeSetVertexTexture(long enc, int index, long tex);
    public static native void pomRpeSetVertexSampler(long enc, int index, long sampler);
    public static native void pomRpeSetFragmentTexture(long enc, int index, long tex);
    public static native void pomRpeSetFragmentSampler(long enc, int index, long sampler);
    public static native void pomRpeSetVertexBytes(long enc, int index, long ptr, int len);
    public static native void pomRpeSetFragmentBytes(long enc, int index, long ptr, int len);
    public static native void pomRpeSetViewport(long enc, double x, double y,
                                                double w, double h, double zn, double zf);
    public static native void pomRpeSetScissor(long enc, long x, long y, long w, long h);
    public static native void pomRpeSetBlendColor(long enc, float r, float g, float b, float a);
    public static native void pomRpeSetDepthBias(long enc, float bias, float slope, float clamp);
    public static native void pomRpeSetFillMode(long enc, int mode);
    public static native void pomRpeSetCullMode(long enc, int mode);
    /** winding: MTLWinding raw（clockwise=0/counterClockwise=1；R7 显式化）。 */
    public static native void pomRpeSetFrontFacing(long enc, int winding);

    // ---- P1b 启用：lib/fn/dss/fence 工厂（native 已导出，P1a Java 无调用点） ----
    /** 编译 MSL 源码 → MTLLibrary 句柄（0=失败见 lastError）。 */
    public static native long pomLibCreate(long dev, String msl);
    /** 从 lib 取 MTLFunction 句柄。 */
    public static native long pomFnCreate(long lib, String name);
    /** cmp=MTLCompareFunction raw；wr=0/1 深度写；stencilPacked 见 SPI_MAP §E2。 */
    public static native long pomDssCreate(long dev, int cmp, int wr, long stencilPacked);
    /** MTLFence（encoder 边界跟踪）。 */
    public static native long pomFenceCreate(long dev);

    // ---- P2/A1 完成追踪（MTLSharedEvent，D27）----
    public static native long pomEventCreate(long dev);
    /** commit 前调：信号值编码进 cb 尾部（GPU 执行至此置位）。 */
    public static native void pomEventSignal(long cb, long evt, long value);
    /** 已置位值（无阻塞读）。 */
    public static native long pomEventValue(long evt);
    /** 阻塞至 signaledValue≥value；返 1=置位/0=超时。 */
    public static native int pomEventWait(long evt, long value, long timeoutMs);
    /** indexType: 0=UInt16,1=UInt32（MTLIndexType raw）。 */
    public static native void pomRpeDrawIndexed(long enc, int prim, int indexType,
                                                long indexBuf, long indexOffset, long count);

    /** D29/P2b：MultiDrawBatch 单次 JNI 批——native 循环 baseVertex 绘制；
     *  pElemPtr=i64[]/pElemCount=pBaseVertex=i32[] 裸指针；
     *  返=(issued<<32)|skipped（count<=0 不计），-1=参数失败。 */
    public static native long pomRpeDrawIndexedBVN(long enc, int prim, int indexType,
            long indexBuf, long iboSize, long vboSize, long vStride,
            long pElemPtr, long pElemCount, long pBaseVertex, int n);
    /** P2/m3：带 baseVertex 的 indexed draw（Embeddium MultiDrawBatch 逐条展开）。 */
    public static native void pomRpeDrawIndexedBV(long enc, int prim, int indexType,
                                                  long indexBuf, long indexOffset,
                                                  long count, long baseVertex);

    /** L2v2 合并索引烘焙：逐命令 srcPtrs[i]（elemOff 处有效字节地址，0=skip）
     *  读 srcIdxType(0=u16/1=u32) 索引 +baseV 写 dst u32 流；对界同 BVN。
     *  返=(written<<32)|skipped；-1=参数失败。 */
    public static native long pomMergeBake(long dstBuf,
            long pElemPtr, long pElemCount, long pBaseVertex, long pSrcPtrs,
            int n, int srcIdxType, long iboSize, long vboSize,
            long vStride, long dstCap);

    // ---- pipeline（P1a ABI 补齐；P1b shader 链才消费） ----
    /** blendDescPacked 位打包见 SPI_MAP §E2；**vtxDescPacked 实为 retained MTLVertexDescriptor
     *  句柄（非位打包！0=无）**——工厂 pomVtxDescCreate 待 P1c，勿传小整数（I-b）。附件三格式进 key。 */
    // ---- binary archive（P2d G5：RPS 编译产物磁盘缓存）----
    /** 装载 path（不存在=新建空档）；成功后登记为当前 archive（rps 自动记录）。 */
    public static native long pomBinArchiveOpen(long dev, String path);
    /** 当前记录内容序列化落盘；返 1=成功（0+错误槽）。 */
    public static native long pomBinArchiveSave(long arch, String path);

    public static native long pomRpsCreate(long dev, long vfn, long ffn,
                                           long blendDescPacked, long vtxDescPacked,
                                           int colorFmt, int depthFmt, int stencilFmt);
    /** min/mag/mip = MTLSamplerMinMagFilter/MipFilter raw；
     *  sAddr/tAddr/rAddr = MTLSamplerAddressMode raw（P1e：S/T/R 独立槽，
     *  GL WRAP_S≠WRAP_T 不再塌缩）；lodMin/lodMax→lodClamp（I-5）。 */
    public static native long pomSamplerCreate(long dev, int min, int mag, int mip,
                                               int sAddr, int tAddr, int rAddr,
                                               float lodMin, float lodMax,
                                               int aniso, int cmpMode, int cmpFunc);
    /**
     * MTLVertexDescriptor 物化（P1c 定稿，SPI_MAP §E2a）：
     * attribs=[mtlVertexFormat,offset,bufferIndex]×attribCount int 三联
     * （槽位=数组位置 i，fmt=0 → 该槽留空=GL disable 语义）；
     * layouts=[bufferIndex,stride,stepRate]×layoutCount（stepRate=0→perVertex）。
     * @return retained MTLVertexDescriptor 句柄（pomRelease 释放）；0=失败见 lastError
     */
    public static native long pomVtxDescCreate(int attribCount, long attribsPtr,
                                               int layoutCount, long layoutsPtr);

    // ---- blit ----
    public static native long pomBlitBegin(long cb);
    public static native void pomBlitCopyTexToBuf(long enc, long tex, int level,
                                                  long buf, long rowBytes);
    /** dst origin 必带（texSubImage2D offset，R2/M-2）；srcOff=staging bump 偏移。 */
    public static native void pomBlitCopyBufToTex(long enc, long srcBuf, long dstTex,
                                                  int level, int dstX, int dstY, int w, int h,
                                                  long srcOff, long srcRowBytes);
    public static native void pomBlitCopyBufToBuf(long enc, long src, long dst,
                                                  long srcOff, long dstOff, long size);
    /** R4：区域拷贝（Metal 原点/尺寸，Java 侧已做 GL→Metal Y 翻与 clamp）。G4：level/slice。 */
    public static native void pomBlitCopyTexToTex(long enc, long srcTex, long dstTex,
            int sx, int sy, int dx, int dy, int w, int h,
            int srcLevel, int srcSlice, int dstLevel, int dstSlice);
}
