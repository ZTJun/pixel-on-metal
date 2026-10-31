package com.pixelonmetal.shader;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 装箱单测：字段值按 std140 形状写进 shadow buffer
 * （mat3 三段列、数组 stride、int/float 双容器）。
 */
class PomUboShadowTest {

    private static PomUboShadow shadowOf(PomUboLayout.Spec... specs) {
        return new PomUboShadow(PomUboLayout.build(List.of(specs)));
    }

    @Test
    void vecAndScalarPack() {
        PomUboShadow s = shadowOf(
                PomUboLayout.Spec.fromJson("ColorModulator", "float", 4),
                PomUboLayout.Spec.fromJson("FogEnd", "float", 1));
        s.write("ColorModulator", null, FloatBuffer.wrap(new float[]{1f, 0.5f, 0.25f, 1f}), false);
        s.write("FogEnd", null, FloatBuffer.wrap(new float[]{42f}), false);
        ByteBuffer b = s.buffer();
        assertEquals(1f, b.getFloat(0));
        assertEquals(0.5f, b.getFloat(4));
        assertEquals(0.25f, b.getFloat(8));
        assertEquals(1f, b.getFloat(12));
        assertEquals(42f, b.getFloat(16));   // FogEnd @ off 16（vec4 后）
        assertTrue(s.dirty());
    }

    @Test
    void mat3ThreeVec4Columns() {
        PomUboShadow s = shadowOf(PomUboLayout.Spec.fromJson("IViewRotMat", "matrix3x3", 9));
        float[] m = {1, 2, 3, 4, 5, 6, 7, 8, 9};      // 列优先 3×3
        s.write("IViewRotMat", null, FloatBuffer.wrap(m), false);
        ByteBuffer b = s.buffer();
        for (int c = 0; c < 3; c++) {               // 每列 16B stride，前 12B 数据
            for (int r = 0; r < 3; r++) {
                assertEquals(m[c * 3 + r], b.getFloat(c * 16 + r * 4), "col" + c + " row" + r);
            }
        }
    }

    @Test
    void intFieldsPackAsInt() {
        PomUboShadow s = shadowOf(PomUboLayout.Spec.fromJson("FogShape", "int", 1));
        s.write("FogShape", IntBuffer.wrap(new int[]{2}), null, true);
        assertEquals(2, s.buffer().getInt(0));
    }

    @Test
    void arrayStride16() {
        PomUboShadow s = shadowOf(PomUboLayout.Spec.fromJson("Layers", "float", 15));
        float[] v = new float[15];
        for (int i = 0; i < 15; i++) v[i] = i + 0.5f;
        s.write("Layers", null, FloatBuffer.wrap(v), false);
        ByteBuffer b = s.buffer();
        for (int i = 0; i < 15; i++) {
            assertEquals(i + 0.5f, b.getFloat(i * 16));   // 每元素一个 16B 槽
        }
    }

    @Test
    void unknownNameSilentlySkipped() {
        PomUboShadow s = shadowOf(PomUboLayout.Spec.fromJson("A", "float", 1));
        s.write("Missing", null, FloatBuffer.wrap(new float[]{1f}), false);
        assertFalse(s.dirty());    // 未命中字段不标 dirty
    }

    @Test
    void flushWithoutBridgeReturnsFalse() {
        PomUboShadow s = shadowOf(PomUboLayout.Spec.fromJson("A", "float", 1));
        assertFalse(s.flush(0));          // enc=0
        assertFalse(s.flush(12345));      // 桥 UNINIT → false
        s.release();
    }
}
