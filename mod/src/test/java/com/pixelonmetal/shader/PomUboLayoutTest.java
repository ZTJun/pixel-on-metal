package com.pixelonmetal.shader;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * std140 布局规则单测：标量/vec/mat/数组的对齐、offset、块总长与块文本。
 */
class PomUboLayoutTest {

    @Test
    void scalarAndVecAlignment() {
        PomUboLayout l = PomUboLayout.build(List.of(
                PomUboLayout.Spec.fromJson("FogEnd", "float", 1),       // off 0, align 4
                PomUboLayout.Spec.fromJson("ScreenSize", "float", 2),   // vec2 off 8
                PomUboLayout.Spec.fromJson("FogColor", "float", 4),     // vec4 off 16
                PomUboLayout.Spec.fromJson("FogShape", "int", 1)        // int off 32
        ));
        assertNotNull(l);
        assertEquals(0, l.field("FogEnd").offset);
        assertEquals(8, l.field("ScreenSize").offset);
        assertEquals(16, l.field("FogColor").offset);
        assertEquals(32, l.field("FogShape").offset);
        assertEquals(48, l.size());          // round16(36) = 48
        assertTrue(l.field("FogShape").intKind);
    }

    @Test
    void vec3PacksNextMemberIntoTail() {
        // glslang std140 实测：vec3 base-align 16 但 size 12——后续标量挤进尾 4B
        //（SPIRV-Cross 生成 packed_float3；审计 B-1：按 size16 排会整体偏移 +4）
        PomUboLayout l = PomUboLayout.build(List.of(
                PomUboLayout.Spec.fromJson("Light0_Direction", "float", 3),
                PomUboLayout.Spec.fromJson("FogEnd", "float", 1)
        ));
        assertEquals(0, l.field("Light0_Direction").offset);
        assertEquals(12, l.field("FogEnd").offset);
        assertEquals(16, l.size());
    }

    @Test
    void matricesColumnStrided() {
        PomUboLayout l = PomUboLayout.build(List.of(
                PomUboLayout.Spec.fromJson("ModelViewMat", "matrix4x4", 16), // 4列×16B
                PomUboLayout.Spec.fromJson("IViewRotMat", "matrix3x3", 9)    // 3列×16B
        ));
        PomUboLayout.Field mv = l.field("ModelViewMat");
        assertEquals(0, mv.offset);
        assertEquals(64, mv.size);
        assertEquals(4, mv.cols);
        assertEquals(4, mv.colFloats);
        PomUboLayout.Field iv = l.field("IViewRotMat");
        assertEquals(64, iv.offset);
        assertEquals(48, iv.size);
        assertEquals(3, iv.cols);
        assertEquals(3, iv.colFloats);
        assertEquals(112, l.size());
    }

    @Test
    void arrayStrideIs16() {
        // JSON count>4 → name[count] 数组，std140 元素 stride=16
        PomUboLayout l = PomUboLayout.build(List.of(
                PomUboLayout.Spec.fromJson("Waves", "float", 6),
                PomUboLayout.Spec.fromJson("After", "float", 1)
        ));
        PomUboLayout.Field w = l.field("Waves");
        assertEquals(6, w.arrayLen);
        assertEquals(16, w.elemStride);
        assertEquals(96, w.size);
        assertEquals(96, l.field("After").offset);
        assertEquals(112, l.size());
    }

    @Test
    void blockDeclAnonymousInjectsMemberNames() {
        PomUboLayout l = PomUboLayout.build(List.of(
                PomUboLayout.Spec.fromJson("ModelViewMat", "matrix4x4", 16),
                PomUboLayout.Spec.fromJson("EndPortalLayers", "float", 15)
        ));
        String decl = l.blockDecl();
        assertTrue(decl.contains("layout(std140, binding = 0) uniform PomUniforms {"));
        assertTrue(decl.contains("mat4 ModelViewMat;"));
        assertTrue(decl.contains("float EndPortalLayers[15];"));
        assertTrue(decl.trim().endsWith("};"));
        // 匿名块：块体后无实例名——成员名直接进作用域
        assertFalse(decl.contains("} pom"));
    }

    @Test
    void fromGlslExtraTypes() {
        assertEquals("vec3", PomUboLayout.Spec.fromGlsl("X", "vec3", 1).glslType);
        assertEquals("mat4", PomUboLayout.Spec.fromGlsl("Y", "mat4", 1).glslType);
        assertTrue(PomUboLayout.Spec.fromGlsl("F", "int", 1).intKind);
        assertEquals(2, PomUboLayout.Spec.fromGlsl("G", "float", 2).arrayLen);
    }

    @Test
    void emptySpecYieldsNullLayout() {
        assertNull(PomUboLayout.build(List.of()));
    }
}
