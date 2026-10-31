package com.pixelonmetal.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PomMtl 纯函数测试：枚举映射与 §E2a blendDescPacked 位打包。
 */
class PomMtlTest {

    // ---- vertexFormat ----

    @Test
    void vertexFormat_float() {
        assertEquals(PomMtl.VTX_FLOAT, PomMtl.vertexFormat(5126, 1, false, false));
        assertEquals(PomMtl.VTX_FLOAT2, PomMtl.vertexFormat(5126, 2, false, false));
        assertEquals(PomMtl.VTX_FLOAT3, PomMtl.vertexFormat(5126, 3, false, false));
        assertEquals(PomMtl.VTX_FLOAT4, PomMtl.vertexFormat(5126, 4, false, false));
    }

    @Test
    void vertexFormat_color_normal() {
        // vanilla COLOR=UBYTE4 normalized → uchar4Normalized；NORMAL=BYTE3 normalized → char3Normalized
        assertEquals(9, PomMtl.vertexFormat(5121, 4, true, false));   // UChar4Normalized
        assertEquals(11, PomMtl.vertexFormat(5120, 3, true, false));  // Char3Normalized
    }

    @Test
    void vertexFormat_ipointer() {
        // vanilla UV 非 float → IPointer 整型路径（normalized 标志无关）
        assertEquals(13, PomMtl.vertexFormat(5123, 2, false, true));  // UShort2
        assertEquals(37, PomMtl.vertexFormat(5125, 2, false, true));  // UInt2
        assertEquals(33, PomMtl.vertexFormat(5124, 2, false, true));  // Int2
        // integer=true 时 normalized 被忽略
        assertEquals(13, PomMtl.vertexFormat(5123, 2, true, true));
    }

    @Test
    void vertexFormat_edge() {
        assertEquals(0, PomMtl.vertexFormat(5126, 0, false, false));  // size=0
        assertEquals(0, PomMtl.vertexFormat(5126, 5, false, false));  // size>4
        assertEquals(0, PomMtl.vertexFormat(9999, 2, false, false));  // 未知 glType
        // 1 分量补集（MU 枚举 45-53）
        assertEquals(45, PomMtl.vertexFormat(5121, 1, false, false)); // UChar
        assertEquals(47, PomMtl.vertexFormat(5121, 1, true, false));  // UCharNormalized
        assertEquals(50, PomMtl.vertexFormat(5122, 1, false, false)); // Short
        assertEquals(52, PomMtl.vertexFormat(5122, 1, true, false));  // ShortNormalized
    }

    // ---- blend ----

    @Test
    void blendFactor_all() {
        assertEquals(0, PomMtl.blendFactor(0));        // ZERO
        assertEquals(1, PomMtl.blendFactor(1));        // ONE
        assertEquals(2, PomMtl.blendFactor(768));      // SRC_COLOR
        assertEquals(3, PomMtl.blendFactor(769));
        assertEquals(4, PomMtl.blendFactor(770));      // SRC_ALPHA
        assertEquals(5, PomMtl.blendFactor(771));
        assertEquals(8, PomMtl.blendFactor(772));      // DST_ALPHA
        assertEquals(9, PomMtl.blendFactor(773));
        assertEquals(6, PomMtl.blendFactor(774));      // DST_COLOR
        assertEquals(7, PomMtl.blendFactor(775));
        assertEquals(10, PomMtl.blendFactor(776));     // SRC_ALPHA_SATURATE
        assertEquals(11, PomMtl.blendFactor(32769));   // CONSTANT_COLOR
        assertEquals(12, PomMtl.blendFactor(32770));
        assertEquals(13, PomMtl.blendFactor(32771));   // CONSTANT_ALPHA
        assertEquals(14, PomMtl.blendFactor(32772));
        assertEquals(1, PomMtl.blendFactor(-12345));   // 未识别 → ONE 兜底
    }

    @Test
    void blendOp_all() {
        assertEquals(0, PomMtl.blendOp(32774));        // FUNC_ADD
        assertEquals(1, PomMtl.blendOp(32778));        // FUNC_SUBTRACT
        assertEquals(2, PomMtl.blendOp(32779));        // FUNC_REVERSE_SUBTRACT
        assertEquals(3, PomMtl.blendOp(32775));        // MIN
        assertEquals(4, PomMtl.blendOp(32776));        // MAX
        assertEquals(0, PomMtl.blendOp(0));            // 未识别 → ADD
    }

    @Test
    void compareFunc_all() {
        int[] gl = {512, 513, 514, 515, 516, 517, 518, 519};
        int[] mtl = {0, 1, 2, 3, 4, 5, 6, 7};
        for (int i = 0; i < gl.length; i++) {
            assertEquals(mtl[i], PomMtl.compareFunc(gl[i]), "gl=" + gl[i]);
        }
        assertEquals(3, PomMtl.compareFunc(-1));       // 未识别 → LEQUAL
    }

    @Test
    void primitiveType_modes() {
        assertEquals(3, PomMtl.primitiveType(4));      // TRIANGLES/QUADS/LINES
        assertEquals(4, PomMtl.primitiveType(5));      // TRIANGLE_STRIP/LINE_STRIP
        assertEquals(1, PomMtl.primitiveType(1));      // DEBUG_LINES
        assertEquals(2, PomMtl.primitiveType(3));      // DEBUG_LINE_STRIP
        assertEquals(0, PomMtl.primitiveType(0));      // POINTS
        assertEquals(-1, PomMtl.primitiveType(6));     // FAN → 映射层仍 -1（draw 层 expandFan 展开）
        assertEquals(-1, PomMtl.primitiveType(7));     // QUADS 直发（不该出现）
    }

    @Test
    void indexType_map() {
        assertEquals(0, PomMtl.indexType(5123));       // USHORT → UInt16
        assertEquals(1, PomMtl.indexType(5125));       // UINT → UInt32
        assertEquals(-1, PomMtl.indexType(5121));      // BYTE → 拒绝
    }

    // ---- sampler ----

    @Test
    void minFilterPacked_all() {
        assertEquals((0 << 8) | 0, PomMtl.minFilterPacked(9728));  // NEAREST → (nearest, off)
        assertEquals((1 << 8) | 0, PomMtl.minFilterPacked(9729));  // LINEAR → (linear, off)
        assertEquals((0 << 8) | 1, PomMtl.minFilterPacked(9984));  // N_M_N
        assertEquals((1 << 8) | 1, PomMtl.minFilterPacked(9985));  // L_M_N
        assertEquals((0 << 8) | 2, PomMtl.minFilterPacked(9986));  // N_M_L
        assertEquals((1 << 8) | 2, PomMtl.minFilterPacked(9987));  // L_M_L
    }

    @Test
    void addressMode_all() {
        assertEquals(2, PomMtl.addressMode(10497));    // REPEAT
        assertEquals(3, PomMtl.addressMode(33648));    // MIRRORED_REPEAT
        assertEquals(0, PomMtl.addressMode(33071));    // CLAMP_TO_EDGE
        assertEquals(0, PomMtl.addressMode(10496));    // 旧 CLAMP → clampToEdge 近似
    }

    // ---- packBlend / writeMask（§E2a 位布局）----

    @Test
    void packBlend_layout() {
        // blend off + 全写：bit0=0, writeMask=15@[23:26]
        long off = PomMtl.packBlend(false, 1, 0, 0, 1, 0, 0, 15);
        assertEquals(0, off & 1);
        assertEquals(15, (off >> 23) & 0xF);
        // blend on + srcAlpha/oneMinusSrcAlpha + ADD + mask=rgba
        long on = PomMtl.packBlend(true, 4, 5, 0, 4, 5, 0, 15);
        assertEquals(1, on & 1);
        assertEquals(4, (on >> 1) & 0xF);   // srcRGB
        assertEquals(5, (on >> 5) & 0xF);   // dstRGB
        assertEquals(0, (on >> 9) & 0x7);   // colorOp=ADD
        assertEquals(4, (on >> 12) & 0xF);  // srcAlpha
        assertEquals(5, (on >> 16) & 0xF);  // dstAlpha
        assertEquals(0, (on >> 20) & 0x7);  // alphaOp
        assertEquals(15, (on >> 23) & 0xF); // writeMask
    }

    @Test
    void packBlend_maskOnly() {
        // colorMask(false,false,false,true) → writeMask=8（契约层位序 alpha=8）
        long p = PomMtl.packBlend(false, 1, 0, 0, 1, 0, 0, 8);
        assertEquals(8, (p >> 23) & 0xF);
    }

    @Test
    void writeMask_bits() {
        assertEquals(15, PomMtl.writeMask(true, true, true, true));
        assertEquals(0, PomMtl.writeMask(false, false, false, false));
        assertEquals(8, PomMtl.writeMask(false, false, false, true)); // alpha only
        assertEquals(1, PomMtl.writeMask(true, false, false, false)); // red only
        assertEquals(7, PomMtl.writeMask(true, true, true, false));   // rgb
    }

    @Test
    void packBlend_fieldIsolation() {
        // 字段溢出截断：factor>15 只取 4bit，op>7 只取 3bit
        long p = PomMtl.packBlend(true, 0xFF, 0xFF, 0xF, 0xFF, 0xFF, 0xF, 0xFF);
        assertEquals(0xF, (p >> 1) & 0xF);
        assertEquals(0x7, (p >> 9) & 0x7);
        assertTrue((p & 1) == 1);
    }
}
