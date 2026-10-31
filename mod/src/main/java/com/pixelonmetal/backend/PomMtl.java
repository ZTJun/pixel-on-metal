package com.pixelonmetal.backend;

/**
 * GL→MTL 枚举映射与描述符位打包（P1c；映射值照抄 vendor/metallum
 * MetalConversions.java:63-193 与 MetalUniversal mtl/*.java 的 raw 枚举）。
 *
 * blendDescPacked 位布局按 SPI_MAP §E2a 定稿（与 native pomRpsCreate 解码契约）：
 *   [0]     blendEnabled
 *   [1:4]   srcRGB factor   MTLBlendFactor raw（4bit，vanilla 因子 0-14）
 *   [5:8]   dstRGB factor
 *   [9:11]  color op        MTLBlendOperation raw（0-4）
 *   [12:15] srcAlpha factor
 *   [16:19] dstAlpha factor
 *   [20:22] alpha op
 *   [23:26] writeMask       契约层位序 red=1|green=2|blue=4|alpha=8（全写=15；
 *                         注意非 Apple MTLColorWriteMask raw 序，native 负责转译）
 *   [27]    present 哨兵    恒 1——全零组合（blend 关+全 ZERO+writeMask 0）真实
 *                         可达（_blendFuncSeparate(ZERO,ZERO,ZERO,ZERO)+colorMask
 *                         全 F），若无哨兵 packed==0 会撞 native「0=直通默认」→
 *                         writeMask 被吞为 .all（shader-audit S-6）。
 * 传字面 0 = 直通默认（native 语义：blend 关 + writeMask all）；packBlend 产物
 * 永非零（哨兵保底）。
 */
public final class PomMtl {
    private PomMtl() {}

    // ---- MTLVertexFormat raw（MU MTLVertexFormat.java 同序）----
    public static final int VTX_INVALID = 0;
    public static final int VTX_UCHAR2 = 1, VTX_UCHAR3 = 2, VTX_UCHAR4 = 3;
    public static final int VTX_CHAR2 = 4, VTX_CHAR3 = 5, VTX_CHAR4 = 6;
    public static final int VTX_UCHAR2_N = 7, VTX_UCHAR3_N = 8, VTX_UCHAR4_N = 9;
    public static final int VTX_CHAR2_N = 10, VTX_CHAR3_N = 11, VTX_CHAR4_N = 12;
    public static final int VTX_USHORT2 = 13, VTX_USHORT3 = 14, VTX_USHORT4 = 15;
    public static final int VTX_SHORT2 = 16, VTX_SHORT3 = 17, VTX_SHORT4 = 18;
    public static final int VTX_USHORT2_N = 19, VTX_USHORT3_N = 20, VTX_USHORT4_N = 21;
    public static final int VTX_SHORT2_N = 22, VTX_SHORT3_N = 23, VTX_SHORT4_N = 24;
    public static final int VTX_FLOAT = 28, VTX_FLOAT2 = 29, VTX_FLOAT3 = 30, VTX_FLOAT4 = 31;
    public static final int VTX_INT = 32, VTX_INT2 = 33, VTX_INT3 = 34, VTX_INT4 = 35;
    public static final int VTX_UINT = 36, VTX_UINT2 = 37, VTX_UINT3 = 38, VTX_UINT4 = 39;
    // 1 分量补集（MU 枚举 45-53）
    public static final int VTX_UCHAR = 45, VTX_CHAR = 46;
    public static final int VTX_UCHAR_N = 47, VTX_CHAR_N = 48;
    public static final int VTX_USHORT = 49, VTX_SHORT = 50;
    public static final int VTX_USHORT_N = 51, VTX_SHORT_N = 52;

    // ---- MTLBlendFactor raw ----
    public static final int BF_ZERO = 0, BF_ONE = 1;
    public static final int BF_SRC_COLOR = 2, BF_ONE_MINUS_SRC_COLOR = 3;
    public static final int BF_SRC_ALPHA = 4, BF_ONE_MINUS_SRC_ALPHA = 5;
    public static final int BF_DST_COLOR = 6, BF_ONE_MINUS_DST_COLOR = 7;
    public static final int BF_DST_ALPHA = 8, BF_ONE_MINUS_DST_ALPHA = 9;
    public static final int BF_SRC_ALPHA_SATURATE = 10;
    public static final int BF_BLEND_COLOR = 11, BF_ONE_MINUS_BLEND_COLOR = 12;
    public static final int BF_BLEND_ALPHA = 13, BF_ONE_MINUS_BLEND_ALPHA = 14;

    // ---- MTLBlendOperation raw ----
    public static final int BOP_ADD = 0, BOP_SUBTRACT = 1, BOP_REV_SUBTRACT = 2;
    public static final int BOP_MIN = 3, BOP_MAX = 4;

    // ---- MTLCompareFunction raw ----
    public static final int CMP_NEVER = 0, CMP_LESS = 1, CMP_EQUAL = 2, CMP_LEQUAL = 3;
    public static final int CMP_GREATER = 4, CMP_NOTEQUAL = 5, CMP_GEQUAL = 6, CMP_ALWAYS = 7;

    // ---- MTLPrimitiveType raw ----
    public static final int PRIM_POINT = 0, PRIM_LINE = 1, PRIM_LINE_STRIP = 2;
    public static final int PRIM_TRIANGLE = 3, PRIM_TRIANGLE_STRIP = 4;

    // ---- MTLIndexType raw ----
    public static final int IDX_U16 = 0, IDX_U32 = 1;

    // ---- MTLSampler* raw ----
    public static final int SAMP_NEAREST = 0, SAMP_LINEAR = 1;      // min/mag
    public static final int SAMP_MIP_OFF = 0, SAMP_MIP_NEAREST = 1, SAMP_MIP_LINEAR = 2;
    public static final int ADDR_CLAMP = 0, ADDR_MIRROR_CLAMP = 1, ADDR_REPEAT = 2,
            ADDR_MIRROR_REPEAT = 3, ADDR_CLAMP_ZERO = 4, ADDR_CLAMP_BORDER = 5;

    // ---- MTLLoadAction/StoreAction raw ----
    public static final int LOAD_DONTCARE = 0, LOAD_LOAD = 1, LOAD_CLEAR = 2;
    public static final int STORE_STORE = 1;

    // ---- MTLCullMode/MTLWinding/MTLTriangleFillMode raw ----
    public static final int CULL_NONE = 0, CULL_FRONT = 1, CULL_BACK = 2;
    /** 正面 winding 恒 clockwise：SPVC FLIP_VERTEX_Y 将 NDC y 取反，
     *  GL CCW 正面在 Metal framebuffer 坐标翻转为 CW——与上游
     *  MetalRenderPass.java:534（metallum/MU/Prisma 三家同法）一致。 */
    public static final int WINDING_FRONT = 0;
    public static final int FILL_FILL = 0;

    /**
     * GL vertex attrib → MTLVertexFormat（MetalConversions.java:63-111 等价物）。
     * @param glType 5120/5121/5122/5123/5124/5125/5126（BYTE..FLOAT）
     * @param size 分量数 1-4（GL size 参数）
     * @param normalized glVertexAttribPointer normalized 实参
     * @param integer glVertexAttribIPointer 路径（强制非 normalized 整型格式）
     * @return MTLVertexFormat raw；不支持组合返 0（调用方按 warn-skip 处理）
     */
    public static int vertexFormat(int glType, int size, boolean normalized, boolean integer) {
        if (size < 1 || size > 4) return VTX_INVALID;
        switch (glType) {
            case 5126: // FLOAT（normalized 标志对 float 无意义，GL 忽略）
                return new int[]{VTX_FLOAT, VTX_FLOAT2, VTX_FLOAT3, VTX_FLOAT4}[size - 1];
            case 5121: // UBYTE
                if (integer || !normalized)
                    return new int[]{VTX_UCHAR, VTX_UCHAR2, VTX_UCHAR3, VTX_UCHAR4}[size - 1];
                return new int[]{VTX_UCHAR_N, VTX_UCHAR2_N, VTX_UCHAR3_N, VTX_UCHAR4_N}[size - 1];
            case 5120: // BYTE
                if (integer || !normalized)
                    return new int[]{VTX_CHAR, VTX_CHAR2, VTX_CHAR3, VTX_CHAR4}[size - 1];
                return new int[]{VTX_CHAR_N, VTX_CHAR2_N, VTX_CHAR3_N, VTX_CHAR4_N}[size - 1];
            case 5123: // USHORT
                if (integer || !normalized)
                    return new int[]{VTX_USHORT, VTX_USHORT2, VTX_USHORT3, VTX_USHORT4}[size - 1];
                return new int[]{VTX_USHORT_N, VTX_USHORT2_N, VTX_USHORT3_N, VTX_USHORT4_N}[size - 1];
            case 5122: // SHORT
                if (integer || !normalized)
                    return new int[]{VTX_SHORT, VTX_SHORT2, VTX_SHORT3, VTX_SHORT4}[size - 1];
                return new int[]{VTX_SHORT_N, VTX_SHORT2_N, VTX_SHORT3_N, VTX_SHORT4_N}[size - 1];
            case 5125: // UINT（normalized 无对应 Metal 格式 → 按非归一整型处理，同上游）
                return new int[]{VTX_UINT, VTX_UINT2, VTX_UINT3, VTX_UINT4}[size - 1];
            case 5124: // INT（同上）
                return new int[]{VTX_INT, VTX_INT2, VTX_INT3, VTX_INT4}[size - 1];
            default:
                return VTX_INVALID;
        }
    }

    /** GL blend factor → MTLBlendFactor raw；CONSTANT_*（32770-32773）→ BlendColor/Alpha 系。 */
    public static int blendFactor(int gl) {
        return switch (gl) {
            case 0 -> BF_ZERO;                          // GL_ZERO
            case 1 -> BF_ONE;                           // GL_ONE
            case 768 -> BF_SRC_COLOR;                   // SRC_COLOR
            case 769 -> BF_ONE_MINUS_SRC_COLOR;
            case 770 -> BF_SRC_ALPHA;
            case 771 -> BF_ONE_MINUS_SRC_ALPHA;
            case 772 -> BF_DST_ALPHA;
            case 773 -> BF_ONE_MINUS_DST_ALPHA;
            case 774 -> BF_DST_COLOR;
            case 775 -> BF_ONE_MINUS_DST_COLOR;
            case 776 -> BF_SRC_ALPHA_SATURATE;
            case 32769 -> BF_BLEND_COLOR;               // CONSTANT_COLOR
            case 32770 -> BF_ONE_MINUS_BLEND_COLOR;
            case 32771 -> BF_BLEND_ALPHA;               // CONSTANT_ALPHA
            case 32772 -> BF_ONE_MINUS_BLEND_ALPHA;
            default -> BF_ONE;                          // 未识别按 ONE 兜底（GL 不会到这）
        };
    }

    /** GL blend equation（32774/32778/32779/32776/32775）→ MTLBlendOperation raw。 */
    public static int blendOp(int gl) {
        return switch (gl) {
            case 32774 -> BOP_ADD;                      // FUNC_ADD
            case 32778 -> BOP_SUBTRACT;                 // FUNC_SUBTRACT
            case 32779 -> BOP_REV_SUBTRACT;             // FUNC_REVERSE_SUBTRACT
            case 32775 -> BOP_MIN;                      // MIN
            case 32776 -> BOP_MAX;                      // MAX
            default -> BOP_ADD;
        };
    }

    /** GL depth func（512-519）→ MTLCompareFunction raw。 */
    public static int compareFunc(int gl) {
        return switch (gl) {
            case 512 -> CMP_NEVER;
            case 513 -> CMP_LESS;
            case 514 -> CMP_EQUAL;
            case 515 -> CMP_LEQUAL;
            case 516 -> CMP_GREATER;
            case 517 -> CMP_NOTEQUAL;
            case 518 -> CMP_GEQUAL;
            case 519 -> CMP_ALWAYS;
            default -> CMP_LEQUAL;                      // GL 默认 GL_LESS 附近取安全值
        };
    }

    /**
     * GL drawElements mode → MTLPrimitiveType raw。
     * 1.20.1 VertexFormat.Mode.asGLMode 值域 {1,3,4,5,6}（QUADS=4 由 sequential
     * 索引展开，7 不出现）。6=TRIANGLE_FAN 无 MTL 拓扑恒返 -1——调用方
     * （PomDrawEngine）先经 expandFan 把 fan 展开成三角索引再到此映射（§C#2）。
     */
    public static int primitiveType(int glMode) {
        return switch (glMode) {
            case 0 -> PRIM_POINT;                       // GL_POINTS（vanilla 无调用）
            case 1 -> PRIM_LINE;                        // GL_LINES（DEBUG_LINES）
            case 3 -> PRIM_LINE_STRIP;                  // DEBUG_LINE_STRIP
            case 4 -> PRIM_TRIANGLE;                    // TRIANGLES/QUADS/LINES
            case 5 -> PRIM_TRIANGLE_STRIP;              // TRIANGLE_STRIP/LINE_STRIP
            default -> -1;                              // 6=FAN / 7=QUADS / 其他 → 拒绝
        };
    }

    /** GL index type → MTLIndexType raw；5121(BYTE) 返 -1（P1c 拒绝，晋级 UInt16 入 P1e）。 */
    public static int indexType(int glType) {
        return switch (glType) {
            case 5123 -> IDX_U16;                        // UNSIGNED_SHORT
            case 5125 -> IDX_U32;                        // UNSIGNED_INT
            default -> -1;
        };
    }

    /** GL mag filter → MTLSamplerMinMagFilter raw（mag 只有 NEAREST/LINEAR 两值；
     *  min filter 请走 minFilterPacked 连 mipFilter 一并解析）。 */
    public static int minMagFilter(int gl) {
        return gl == 9728 ? SAMP_NEAREST : SAMP_LINEAR;
    }

    /**
     * GL min filter → (min<<8 | mip) 打包：LINEAR_MIPMAP_LINEAR=9987 等。
     * min filter 组合语义：_MIPMAP_NEAREST→mip=nearest，_MIPMAP_LINEAR→mip=linear。
     */
    public static int minFilterPacked(int gl) {
        return switch (gl) {
            case 9728 -> SAMP_NEAREST << 8 | SAMP_MIP_OFF;             // NEAREST
            case 9729 -> SAMP_LINEAR << 8 | SAMP_MIP_OFF;              // LINEAR
            case 9984 -> SAMP_NEAREST << 8 | SAMP_MIP_NEAREST;         // NEAREST_MIPMAP_NEAREST
            case 9985 -> SAMP_LINEAR << 8 | SAMP_MIP_NEAREST;          // LINEAR_MIPMAP_NEAREST
            case 9986 -> SAMP_NEAREST << 8 | SAMP_MIP_LINEAR;          // NEAREST_MIPMAP_LINEAR
            case 9987 -> SAMP_LINEAR << 8 | SAMP_MIP_LINEAR;           // LINEAR_MIPMAP_LINEAR
            default -> SAMP_LINEAR << 8 | SAMP_MIP_OFF;
        };
    }

    /** GL wrap → MTLSamplerAddressMode raw；10496 CLAMP（1.x 旧值）按 ClampToEdge 近似。 */
    public static int addressMode(int gl) {
        return switch (gl) {
            case 10497 -> ADDR_REPEAT;
            case 33648 -> ADDR_MIRROR_REPEAT;
            case 33071, 10496 -> ADDR_CLAMP;
            default -> ADDR_CLAMP;
        };
    }

    /**
     * blendDescPacked 打包（§E2a 位布局；writeMask 位序 red=1|green=2|blue=4|alpha=8）。
     * 全参已是 MTL raw（blendFactor/blendOp 映射后值）。
     */
    public static long packBlend(boolean enabled, int srcRGB, int dstRGB, int rgbOp,
                                 int srcAlpha, int dstAlpha, int alphaOp, int writeMask) {
        return (enabled ? 1L : 0L)
                | ((long) (srcRGB & 0xF) << 1)
                | ((long) (dstRGB & 0xF) << 5)
                | ((long) (rgbOp & 0x7) << 9)
                | ((long) (srcAlpha & 0xF) << 12)
                | ((long) (dstAlpha & 0xF) << 16)
                | ((long) (alphaOp & 0x7) << 20)
                | ((long) (writeMask & 0xF) << 23)
                | (1L << 27); // present 哨兵（见类注释 [27]）
    }

    /** GL colorMask 四布尔 → §E2a writeMask 位（red=1|green=2|blue=4|alpha=8）。 */
    public static int writeMask(boolean r, boolean g, boolean b, boolean a) {
        return (r ? 1 : 0) | (g ? 2 : 0) | (b ? 4 : 0) | (a ? 8 : 0);
    }
}
