package com.pixelonmetal.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PomVertexArray 影子表与 buildDesc 物化测试（纯 Java，无 native）。
 */
class PomVertexArrayTest {

    /** vanilla Position+Color 单交错流：stride=16，POS=float3@0，COL=ubyte4n@12。 */
    private PomVertexArray vanillaVao() {
        PomVertexArray v = new PomVertexArray(1);
        v.attribPointer(0, 3, 5126, false, 16, 0, 42);   // FLOAT3 pos
        v.attribPointer(1, 4, 5121, true, 16, 12, 42);   // UBYTE4N color
        v.enableAttrib(0, true);
        v.enableAttrib(1, true);
        return v;
    }

    @Test
    void attribShadow_andEnable() {
        PomVertexArray v = new PomVertexArray(7);
        assertEquals(7, v.id());
        v.attribPointer(2, 2, 5123, false, 8, 0, 9);
        PomVertexArray.Attrib a = v.attrib(2);
        assertTrue(a.set);
        assertEquals(2, a.size);
        assertEquals(5123, a.glType);
        assertEquals(8, a.stride);
        assertEquals(9, a.bufId);
        assertEquals(0, a.offset);
        v.enableAttrib(2, true);
        assertTrue(a.enabled);
        v.enableAttrib(2, false);
        assertTrue(!a.enabled);
        // 越界槽位安全忽略
        v.attribPointer(-1, 1, 5126, false, 0, 0, 0);
        v.enableAttrib(99, true);
    }

    @Test
    void integerPointer_setsIntegerFlag() {
        PomVertexArray v = new PomVertexArray(1);
        v.attribIPointer(0, 2, 5123, 8, 0, 5);
        PomVertexArray.Attrib a = v.attrib(0);
        assertTrue(a.integer);
        assertTrue(!a.normalized);
        v.enableAttrib(0, true);
        var d = v.buildDesc();
        assertEquals(13, d.attribs[0]);   // UShort2（integer 路径）
        assertEquals(0, d.badFmt);
    }

    @Test
    void buildDesc_singleGroup() {
        PomVertexArray v = vanillaVao();
        var d = v.buildDesc();
        assertEquals(0, d.badFmt);
        // 槽 0：Float3
        assertEquals(30, d.attribs[0]);   // fmt
        assertEquals(0, d.attribs[1]);    // offset
        assertEquals(0, d.attribs[2]);    // bufferIndex=0（第一组）
        // 槽 1：UChar4Normalized
        assertEquals(9, d.attribs[3]);
        assertEquals(12, d.attribs[4]);
        assertEquals(0, d.attribs[5]);
        // layouts：单组 (bufferIndex=0, stride=16, stepRate=0)
        assertArrayEquals(new int[]{0, 16, 0}, d.layouts);
        assertArrayEquals(new int[]{42}, d.buffers);
    }

    @Test
    void buildDesc_disabledAndUnsetSkipped() {
        PomVertexArray v = new PomVertexArray(1);
        v.attribPointer(0, 3, 5126, false, 12, 0, 1);
        // attrib1 set 但未 enable；attrib0 enable
        v.attribPointer(1, 4, 5126, false, 12, 0, 1);
        v.enableAttrib(0, true);
        var d = v.buildDesc();
        assertEquals(30, d.attribs[0]);
        assertEquals(0, d.attribs[3]);    // 槽1 disabled → fmt=0 占位
        assertEquals(1, d.buffers.length);
    }

    @Test
    void buildDesc_twoBuffers_twoGroups() {
        // 拆分流：buf10 stride12 + buf20 stride8 → 两组 layout
        PomVertexArray v = new PomVertexArray(1);
        v.attribPointer(0, 3, 5126, false, 12, 0, 10);
        v.attribPointer(1, 2, 5126, false, 8, 0, 20);
        v.enableAttrib(0, true);
        v.enableAttrib(1, true);
        var d = v.buildDesc();
        assertEquals(0, d.attribs[2]);    // pos → group0
        assertEquals(1, d.attribs[5]);    // uv → group1
        assertArrayEquals(new int[]{0, 12, 0, 1, 8, 0}, d.layouts);
        assertArrayEquals(new int[]{10, 20}, d.buffers);
    }

    @Test
    void buildDesc_badFmtCounted() {
        PomVertexArray v = new PomVertexArray(1);
        v.attribPointer(0, 5, 5126, false, 20, 0, 1); // size=5 非法
        v.enableAttrib(0, true);
        var d = v.buildDesc();
        assertEquals(1, d.badFmt);
        assertEquals(0, d.attribs[0]);
        assertEquals(0, d.layouts.length);
    }

    @Test
    void fingerprint_stableAndDistinct() {
        PomVertexArray a = vanillaVao();
        PomVertexArray b = vanillaVao();
        assertEquals(a.buildDesc().fingerprint, b.buildDesc().fingerprint);
        b.attribPointer(1, 4, 5121, true, 16, 8, 42); // offset 改 → 指纹变
        assertNotEquals(a.buildDesc().fingerprint, b.buildDesc().fingerprint);
        // disable 后指纹也应变（attribs 全槽哈希）
        PomVertexArray c = vanillaVao();
        c.enableAttrib(1, false);
        assertNotEquals(a.buildDesc().fingerprint, c.buildDesc().fingerprint);
    }

    @Test
    void indexBuffer_shadow() {
        PomVertexArray v = new PomVertexArray(3);
        assertEquals(0, v.indexBuf());
        v.indexBuf(77);
        assertEquals(77, v.indexBuf());
    }
}
