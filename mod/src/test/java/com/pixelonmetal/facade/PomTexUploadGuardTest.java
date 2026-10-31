package com.pixelonmetal.facade;

import com.pixelonmetal.backend.PomTexture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * P2 robustness 高优项的 facade 上传守卫单测（p2-robustness-guide §M3/§R1/§R3）。
 *
 * {@code PomFacade.enqueueTexUpload} 是 texSubImage2D / texImage2D(pixels)
 * / NativeImage.upload 三条入队路径的唯一跨 JNI 汇聚点——Metal blit 越界
 * 是不可捕获 ObjC 异常=进程炸，故 dst 区域 / bpp / pixelStore 先验拒传
 * 全部在 JNI 前完成（INC-11/25 「不翻译先计数」拒传原则）。
 *
 * 覆盖全部纯 Java 可达分支：
 *   dst!=null 走 TEXTURES 登记记录（假 handle 即可——入队路径只读
 *   dims/format/mipLevels，handle 由 flush 期 resolveTex 才解引用）；
 *   dst==null 走 texDims 影子（桥前 texImage 的等价形态）。
 * 不触 PomBridge/native：PomBridge.state() 在入队路径无读取。
 */
class PomTexUploadGuardTest {

    // ---- GL token（与 GlStateManagerMixin/NativeImage 侧同值）----
    private static final int GL_RGBA = 6408, GL_RGBA8 = 32856, GL_RGB = 6407;
    private static final int GL_BGRA = 32993, GL_BGR = 32992;
    private static final int GL_RED = 6403, GL_ALPHA = 6406, GL_LUMINANCE = 6409;
    private static final int GL_LUMINANCE_ALPHA = 6410, GL_RG = 33319;
    private static final int GL_DEPTH_COMPONENT = 6402, GL_DEPTH_STENCIL = 34041;
    private static final int GL_UNSIGNED_BYTE = 5121, GL_UNSIGNED_SHORT = 5123;
    private static final int GL_UNSIGNED_INT = 5125, GL_FLOAT = 5126;
    // ---- MTLPixelFormat raw（PomMtl/glToMtlFormat 口径）----
    private static final int MTL_R8 = 10, MTL_RG8 = 30, MTL_RGBA8 = 70,
            MTL_BGRA8 = 80, MTL_DEPTH32F = 252, MTL_DEPTH32F_S8 = 260;

    /** 测试假 id 段（远离 facade gen 计数器 0x4x000000 与内部负 id 段）。 */
    private static int nextId = 0x7F00_0000;

    private ByteBuffer src;          // 1MB 假上传源（接受路径才解引用）
    private long srcAddr;
    private long rejectBase;         // 每测试前的 uploadReject 基线（计数器是全局累计）

    private static int freshId() { return ++nextId; }

    /** 登记一条「已物化」纹理记录。handle=0：入队路径只读 dims/format/
     *  mipLevels 不解引用；且 release() 对 0 柄跳过 deferRelease——
     *  假柄进 I-10 环会被真桥测试的 onCommitted→pomRelease 当野指针放。 */
    private static void registerTex(int id, int w, int h, int mtlFmt, int mips) {
        PomFacade.TEXTURES.register(new PomTexture(id, 0, w, h, mtlFmt, mips));
    }

    private void upload(int tex, int level, int x, int y, int w, int h,
                        int format, int type) {
        PomFacade.enqueueTexUpload(tex, level, x, y, w, h, format, type, srcAddr);
    }

    @BeforeEach
    void setup() {
        src = MemoryUtil.memAlloc(1 << 20);
        srcAddr = MemoryUtil.memAddress(src);
        rejectBase = PomStats.get("uploadReject");
        PomFacade.UPLOADS.flush(0);       // cb=0 → 清 pending（桥前语义）
        resetPixelStore();
    }

    @AfterEach
    void teardown() {
        MemoryUtil.memFree(src);
        PomFacade.UPLOADS.flush(0);
        resetPixelStore();
        // 测试纹理记录摘除（release 只挂延迟释放环，不触 native）
        for (int id = 0x7F00_0001; id <= nextId; id++) {
            PomFacade.TEXTURES.release(id);
            PomFacade.texDims.remove(id);
        }
    }

    private static void resetPixelStore() {
        PomFacade.unpackAlignment = 4;
        PomFacade.unpackRowLength = 0;
        PomFacade.unpackSkipRows = 0;
        PomFacade.unpackSkipPixels = 0;
    }

    private long rejected() { return PomStats.get("uploadReject") - rejectBase; }
    private int pending() { return PomFacade.UPLOADS.pendingCount(); }

    // ==================== P2-M3：pixelStore skip 参数钳制 ====================

    @Test
    void m3_negativePixelStore_clampedToZero() {
        // P2-M3：负 unpackRowLength/skipRows/skipPixels 钳 0——
        // 未钳时 srcOff<0 → memByteBuffer(ptr+负) 前移 OOB 读（审计 §2.6）。
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        PomFacade.unpackRowLength = -4;
        PomFacade.unpackSkipRows = -2;
        PomFacade.unpackSkipPixels = -1;
        upload(id, 0, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected(), "负 pixelStore 应钳 0 后放行而非拒传");
        assertEquals(1, pending(), "钳 0 后 srcOff=0 → 正常入队");
    }

    @Test
    void m3_rowLengthBelowWidth_rejected() {
        // GL_UNPACK_ROW_LENGTH∈(0,w) 非法（行距装不下一行）→ uploadReject。
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        PomFacade.unpackRowLength = 3;      // 0 < rl=3 < w=4
        upload(id, 0, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(1, rejected());
        assertEquals(0, pending());
    }

    @Test
    void m3_rowLengthEqualOrAboveWidth_accepted() {
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        PomFacade.unpackRowLength = 4;      // rl==w 合法（紧密打包等价）
        upload(id, 0, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected());
        assertEquals(1, pending());

        PomFacade.UPLOADS.flush(0);
        PomFacade.unpackRowLength = 8;      // rl>w 合法（宽行裁剪）
        upload(id, 0, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected());
        assertEquals(1, pending());
    }

    @Test
    void m3_skipRowsPixels_advanceSourceOffset() {
        // skip 组合正值：srcOff = skipR*rowBytes + skipP*bpp——合法且入队
        // （1MB 源足够覆盖 srcOff 偏移）。
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        PomFacade.unpackSkipRows = 2;
        PomFacade.unpackSkipPixels = 1;
        upload(id, 0, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected());
        assertEquals(1, pending());
    }

    @Test
    void m3_alignmentFoldsRowBytes() {
        // UNPACK_ALIGNMENT=8：w=5 RGBA → 行 20B 对齐到 24B；
        // 负 alignment 钳 1 → 行=20B 紧凑。两形态都必须放行。
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        PomFacade.unpackAlignment = 8;
        upload(id, 0, 0, 0, 5, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected());
        assertEquals(1, pending());

        PomFacade.UPLOADS.flush(0);
        PomFacade.unpackAlignment = -3;     // 非法 alignment → 钳 1
        upload(id, 0, 0, 0, 5, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected());
        assertEquals(1, pending());
    }

    // ==================== P2-R1：texSubImage dst 区域对界 ====================

    @Test
    void r1_negativeOrigin_rejected() {
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        upload(id, 0, -1, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        upload(id, 0, 0, -1, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(2, rejected());
        assertEquals(0, pending());
    }

    @Test
    void r1_regionExceedsLevelDims_rejected() {
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        upload(id, 0, 13, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);   // x+w=17>16
        upload(id, 0, 0, 13, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);   // y+h=17>16
        assertEquals(2, rejected());
        // 恰好铺满 level0 是边界合法值
        upload(id, 0, 12, 12, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(2, rejected());
        assertEquals(1, pending());
    }

    @Test
    void r1_levelDimsShrinkPerMip() {
        // 16x16 mips=5 → level4 尺寸 1x1：level 越高对界越严。
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        upload(id, 4, 0, 0, 2, 1, GL_RGBA, GL_UNSIGNED_BYTE);    // w=2>1@level4
        assertEquals(1, rejected());
        upload(id, 4, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE);    // 1x1@level4 恰好
        assertEquals(1, rejected());
        assertEquals(1, pending());
    }

    @Test
    void r1_levelOutOfChain_rejected() {
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);                   // 合法 level∈[0,5)
        upload(id, -1, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        upload(id, 5, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(2, rejected());
        assertEquals(0, pending());
    }

    @Test
    void r1_texDimsShadowPath_sameBounds() {
        // 未物化路径（桥前 texImage）：texDims {w,h,internal,type} 影子推
        // mipCap=满链；与已物化路径同一份对界逻辑。
        int id = freshId();
        PomFacade.texDims.put(id, new int[]{32, 32, GL_RGBA8, GL_UNSIGNED_BYTE});
        upload(id, 0, 30, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);   // x+w=34>32
        assertEquals(1, rejected());
        upload(id, 0, 28, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);   // =32 恰界
        assertEquals(1, rejected());
        assertEquals(1, pending());
        // mipCap=6（32→1）：level5 尺寸 1x1
        upload(id, 5, 0, 0, 2, 1, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(2, rejected());
    }

    @Test
    void r1_unknownTexture_silentDrop() {
        // 无 TEXTURES 记录且无 texDims → P0 影子静默丢（非拒传：
        // 纹理本就未定义过，无从对界）。
        int id = freshId();
        upload(id, 0, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected());
        assertEquals(0, pending());
        // texDims 残缺（len<4）同静默
        PomFacade.texDims.put(id, new int[]{64, 64, GL_RGBA8});
        upload(id, 0, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected());
        assertEquals(0, pending());
    }

    @Test
    void r1_degenerateArgs_silentReturn() {
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        upload(id, 0, 0, 0, 0, 4, GL_RGBA, GL_UNSIGNED_BYTE);   // w=0
        upload(id, 0, 0, 0, 4, -1, GL_RGBA, GL_UNSIGNED_BYTE);  // h<0
        assertEquals(0, rejected());
        assertEquals(0, pending());
        // ptr=0 同静默（空像素指针）
        PomFacade.enqueueTexUpload(id, 0, 0, 0, 4, 4, GL_RGBA, GL_UNSIGNED_BYTE, 0);
        assertEquals(0, rejected());
        assertEquals(0, pending());
    }

    @Test
    void r1_bppMismatch_rejected() {
        // I-h 防护：src bpp≠dst 纹素字节（RGB(3B)→rgba8(4B) 无扩展路径）。
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        upload(id, 0, 0, 0, 4, 4, GL_RGB, GL_UNSIGNED_BYTE);     // 3≠4
        assertEquals(1, rejected());
        assertEquals(0, pending());
    }

    @Test
    void r1_needOverflow_rejected() {
        // need>INT_MAX → memByteBuffer 装不下 → 拒传（假 handle 不解引用，
        // need 溢出检查在 wrap 之前）。
        int id = freshId();
        registerTex(id, 46341, 46341, MTL_RGBA8, 16);
        upload(id, 0, 0, 0, 46341, 46341, GL_RGBA, GL_UNSIGNED_BYTE);
        assertEquals(1, rejected());
        assertEquals(0, pending());
    }

    // ==================== P2-R3：canonical 类校验（已实现）====================

    @Test
    void r3_bgraUploadToRgba8_rejected() {
        // R3 已落：BGRA→rgba8 同字节数异语义 → uploadReject（不再放行换序）。
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        upload(id, 0, 0, 0, 4, 4, GL_BGRA, GL_UNSIGNED_BYTE);
        assertEquals(1, rejected(), "BGRA→rgba8 应 canonical 拒传");
        assertEquals(0, pending());
    }

    @Test
    void r3_bgraUploadToBgra8_accepted() {
        // 同类放行对照：BGRA→bgra8Unorm 是合法直传。
        int id = freshId();
        registerTex(id, 16, 16, MTL_BGRA8, 5);
        upload(id, 0, 0, 0, 4, 4, GL_BGRA, GL_UNSIGNED_BYTE);
        assertEquals(0, rejected());
        assertEquals(1, pending());
    }

    @Test
    void r3_crossCanonicalClass_shouldReject() {
        int id = freshId();
        registerTex(id, 16, 16, MTL_RGBA8, 5);
        upload(id, 0, 0, 0, 4, 4, GL_BGRA, GL_UNSIGNED_BYTE);            // BGRA≠RGBA
        upload(id, 0, 0, 0, 4, 4, GL_DEPTH_COMPONENT, GL_FLOAT);        // depth≠color
        upload(id, 0, 0, 0, 4, 4, GL_DEPTH_STENCIL, GL_UNSIGNED_INT);   // DS 打包≠color
        assertEquals(3, rejected());
        assertEquals(0, pending());
    }

    // ==================== P2-C1：stencil 半接线收口（b 路径降级）====================

    @Test
    void c1_depthStencilInternals_materializeDs() {
        // G2 已接线（pomPassSetStencil ABI + openPass 双挂 + pendingClear.s）：
        // DS 系 internal → depth32Float_stencil8(260) 物化，不再降级 252。
        assertEquals(MTL_DEPTH32F_S8, PomFacade.glToMtlFormat(34041, 0)); // DEPTH_STENCIL
        assertEquals(MTL_DEPTH32F_S8, PomFacade.glToMtlFormat(35056, 0)); // DEPTH24_STENCIL8
        assertEquals(MTL_DEPTH32F_S8, PomFacade.glToMtlFormat(36013, 0)); // DEPTH32F_STENCIL8
    }

    @Test
    void c1_depthOnlyInternals_stayDepth32() {
        // 纯 depth internal 仍 → 252（无 stencil 平面，不被 DS 翻误伤）。
        assertEquals(MTL_DEPTH32F, PomFacade.glToMtlFormat(6402, 0));   // DEPTH_COMPONENT
        assertEquals(MTL_DEPTH32F, PomFacade.glToMtlFormat(33189, 0));  // DEPTH_COMPONENT16
        assertEquals(MTL_DEPTH32F, PomFacade.glToMtlFormat(36012, 0));  // DEPTH_COMPONENT32F
    }

    @Test
    void c1_onlyDsInternalsProduceStencil8() {
        // 收口不变式（翻转后）：仅 DS 系产 260，其余 internal 均不得产——
        // 260 只随真 DS 需求出现，stencil 附件经 resolveStencil 双挂同纹理。
        int[] nonDs = {6402, 33189, 33190, 33191, 36012,
                33319, 33320, 33323, 6410, 6403, 33322, 33325, 33326, 6406, 6409,
                32993, 6408, 32856, 6407, 32854, 32855, 34842, 34843, 35898, 36194};
        for (int internal : nonDs) {
            assertNotEquals(MTL_DEPTH32F_S8, PomFacade.glToMtlFormat(internal, 0),
                    "non-DS internal " + internal + " 不得产 stencil8 格式");
        }
        for (int ds : new int[]{34041, 35056, 36013}) {
            assertEquals(MTL_DEPTH32F_S8, PomFacade.glToMtlFormat(ds, 0));
        }
    }

    @Test
    void c1_knownFormatMapping() {
        // 降级之外的映射档不变（RG/R8/BGRA/RGBA 各自归位）。
        assertEquals(MTL_RG8, PomFacade.glToMtlFormat(33319, 0));   // RG
        assertEquals(MTL_RG8, PomFacade.glToMtlFormat(6410, 0));    // LUMINANCE_ALPHA
        assertEquals(MTL_R8, PomFacade.glToMtlFormat(6406, 0));     // ALPHA
        assertEquals(MTL_R8, PomFacade.glToMtlFormat(6409, 0));     // LUMINANCE
        assertEquals(MTL_BGRA8, PomFacade.glToMtlFormat(32993, 0)); // BGRA
        assertEquals(MTL_RGBA8, PomFacade.glToMtlFormat(6408, 0));  // RGBA
        assertEquals(MTL_RGBA8, PomFacade.glToMtlFormat(0xDEAD, 0));// 未知→rgba8 兜底
    }

    // ==================== P2-M2：zeroReadback 尺寸口径辅助件 ====================

    @Test
    void m2_glFormatBytes_coversCallerShape() {
        // mixin 侧 readback 尺寸=调用方 (format,type)→bpp——窄格式请求
        // 恒按 4B memset 会越调用方缓冲区（审计实锤 OOB）。本表钉住映射档。
        assertEquals(4, PomFacade.glFormatBytes(GL_RGBA, GL_UNSIGNED_BYTE));
        assertEquals(8, PomFacade.glFormatBytes(GL_RGBA, GL_UNSIGNED_SHORT));
        assertEquals(16, PomFacade.glFormatBytes(GL_RGBA, GL_FLOAT));
        assertEquals(3, PomFacade.glFormatBytes(GL_RGB, GL_UNSIGNED_BYTE));
        assertEquals(3, PomFacade.glFormatBytes(GL_BGR, GL_UNSIGNED_BYTE));
        assertEquals(4, PomFacade.glFormatBytes(GL_BGRA, GL_UNSIGNED_BYTE));
        assertEquals(1, PomFacade.glFormatBytes(GL_ALPHA, GL_UNSIGNED_BYTE));
        assertEquals(1, PomFacade.glFormatBytes(GL_LUMINANCE, GL_UNSIGNED_BYTE));
        assertEquals(1, PomFacade.glFormatBytes(GL_RED, GL_UNSIGNED_BYTE));
        assertEquals(1, PomFacade.glFormatBytes(GL_DEPTH_COMPONENT, GL_UNSIGNED_BYTE));
        assertEquals(2, PomFacade.glFormatBytes(GL_RG, GL_UNSIGNED_BYTE));
        assertEquals(2, PomFacade.glFormatBytes(GL_LUMINANCE_ALPHA, GL_UNSIGNED_BYTE));
        // 打包 type（5125=UINT/5130 按实现口径）恒 4B/px
        assertEquals(4, PomFacade.glFormatBytes(GL_RGBA, GL_UNSIGNED_INT));
        assertEquals(4, PomFacade.glFormatBytes(GL_DEPTH_STENCIL, 5130));
    }

    @Test
    void m2_mtlFormatBytes_matchesUploadContract() {
        assertEquals(1, PomFacade.mtlFormatBytes(MTL_R8));
        assertEquals(2, PomFacade.mtlFormatBytes(MTL_RG8));
        assertEquals(4, PomFacade.mtlFormatBytes(MTL_RGBA8));
        assertEquals(4, PomFacade.mtlFormatBytes(MTL_BGRA8));
        assertEquals(4, PomFacade.mtlFormatBytes(MTL_DEPTH32F));
        assertEquals(5, PomFacade.mtlFormatBytes(MTL_DEPTH32F_S8));
    }

    @Test
    void m2_zeroReadback_writesExactlySizeBytes() {
        // 哨兵填充 → memset 区间恰为 size；尾部越界写会直接踩哨兵被本断言抓到。
        ByteBuffer buf = MemoryUtil.memAlloc(64);
        try {
            long p = MemoryUtil.memAddress(buf);
            MemoryUtil.memSet(p, 0xAB, 64);
            PomFacade.zeroReadback(p, 20);
            for (int i = 0; i < 20; i++) {
                assertEquals(0, MemoryUtil.memGetByte(p + i), "idx " + i);
            }
            for (int i = 20; i < 64; i++) {
                assertEquals((byte) 0xAB, MemoryUtil.memGetByte(p + i),
                        "idx " + i + " 越界写");
            }
            // 边界参数：ptr=0 / size=0 / size<0 全部静默不炸
            PomFacade.zeroReadback(0, 16);
            PomFacade.zeroReadback(p, 0);
            PomFacade.zeroReadback(p, -8);
        } finally {
            MemoryUtil.memFree(buf);
        }
    }
}
