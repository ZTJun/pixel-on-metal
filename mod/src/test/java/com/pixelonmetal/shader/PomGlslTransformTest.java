package com.pixelonmetal.shader;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GLSL 文本变换单测：版本升级、uniform→匿名 UBO、sampler binding、
 * 属性/varying location、JSON 之外散置声明的兜底收集。
 */
class PomGlslTransformTest {

    private static List<PomUboLayout.Spec> vanillaSpecs() {
        List<PomUboLayout.Spec> s = new ArrayList<>();
        s.add(PomUboLayout.Spec.fromJson("ModelViewMat", "matrix4x4", 16));
        s.add(PomUboLayout.Spec.fromJson("ProjMat", "matrix4x4", 16));
        s.add(PomUboLayout.Spec.fromJson("ColorModulator", "float", 4));
        s.add(PomUboLayout.Spec.fromJson("ScreenSize", "float", 2));
        return s;
    }

    private static final String VSH = """
            #version 150
            in vec3 Position;
            in vec4 Color;
            uniform mat4 ModelViewMat;
            uniform mat4 ProjMat;
            out vec4 vertexColor;
            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                vertexColor = Color;
            }
            """;

    private static final String FSH = """
            #version 150
            uniform sampler2D Sampler0;
            uniform vec4 ColorModulator;
            in vec4 vertexColor;
            out vec4 fragColor;
            void main() {
                fragColor = vertexColor * texture(Sampler0, vec2(0.5)) * ColorModulator;
            }
            """;

    private static PomGlslTransform.Spec spec() {
        return new PomGlslTransform.Spec(vanillaSpecs(),
                List.of("Sampler0"), List.of("Position", "Color", "UV0", "Normal"));
    }

    @Test
    void versionBumpedAndBlockInjected() {
        List<String> w = new ArrayList<>();
        PomGlslTransform.Out out = PomGlslTransform.transform(VSH, FSH, spec(), w);
        assertTrue(out.vsh().startsWith("#version 450"));
        assertTrue(out.vsh().contains("layout(std140, binding = 0) uniform PomUniforms {"));
        assertTrue(out.vsh().contains("mat4 ModelViewMat;"));
        assertTrue(out.fsh().startsWith("#version 450"));
        assertTrue(w.isEmpty());
    }

    @Test
    void nonSamplerUniformsFoldedIntoBlock() {
        PomGlslTransform.Out out = PomGlslTransform.transform(VSH, FSH, spec(), new ArrayList<>());
        // 散置行被删（留下诊断注释——注释行包含原串，须以行首锚定判定"独立声明行消失"）
        assertFalse(out.vsh().contains("\nuniform mat4 ModelViewMat;"));
        assertTrue(out.vsh().contains("// pom-ubox: uniform mat4 ModelViewMat;"));
        assertFalse(out.fsh().contains("\nuniform vec4 ColorModulator;"));
        assertTrue(out.fsh().contains("mat4 ProjMat;"));   // 块成员两阶段共享
        // 块内成员名保持原名（fsh 的 ColorModulator 引用在块声明里）
        assertTrue(out.fsh().contains("vec4 ColorModulator;"));
    }

    @Test
    void samplersGetExplicitBinding() {
        PomGlslTransform.Out out = PomGlslTransform.transform(VSH, FSH, spec(), new ArrayList<>());
        assertTrue(out.fsh().contains("layout(binding = 1) uniform sampler2D Sampler0;"));
        assertEquals(0, (int) out.samplerUnit().get("Sampler0"));
        // ResBind：sampler 的 binding=1+unit → msl tex/smp = unit
        PomGlslTransform.ResBind rb = out.fBinds().stream()
                .filter(b -> b.binding() == 1).findFirst().orElseThrow();
        assertEquals(0, rb.tex());
        assertEquals(0, rb.smp());
        // UBO：binding0 → buffer29
        assertEquals(29, out.vBinds().get(0).buf());
    }

    @Test
    void attribAndVaryingLocations() {
        PomGlslTransform.Out out = PomGlslTransform.transform(VSH, FSH, spec(), new ArrayList<>());
        assertTrue(out.vsh().contains("layout(location = 0) in vec3 Position;"));
        assertTrue(out.vsh().contains("layout(location = 1) in vec4 Color;"));
        assertTrue(out.vsh().contains("layout(location = 0) out vec4 vertexColor;"));
        // fs in 配对同名 vsh out → 同 location
        assertTrue(out.fsh().contains("layout(location = 0) in vec4 vertexColor;"));
        assertTrue(out.fsh().contains("layout(location = 0) out vec4 fragColor;"));
    }

    @Test
    void extraGlslUniformsJoinBlock() {
        String vshExtra = VSH.replace("void main()",
                "uniform float MyExtra;\nuniform vec3 MyVec;\nvoid main() { float x = MyExtra + MyVec.x;");
        List<String> w = new ArrayList<>();
        PomGlslTransform.Out out = PomGlslTransform.transform(vshExtra, FSH, spec(), w);
        assertNotNull(out.layout().field("MyExtra"));
        assertNotNull(out.layout().field("MyVec"));
        // extras 也被折进块（散置行删，块内有成员）
        assertTrue(out.vsh().contains("// pom-ubox: uniform float MyExtra;"));
        assertTrue(out.vsh().contains("float MyExtra;") && out.vsh().contains("vec3 MyVec;"));
    }

    @Test
    void layoutSizeAcrossBothStages() {
        // mat4×2 + vec4 + vec2：ModelViewMat(64)@0 + ProjMat(64)@64 + ColorModulator(16)@128 + ScreenSize(8)@144
        PomGlslTransform.Out out = PomGlslTransform.transform(VSH, FSH, spec(), new ArrayList<>());
        assertEquals(0, out.layout().field("ModelViewMat").offset);
        assertEquals(64, out.layout().field("ProjMat").offset);
        assertEquals(128, out.layout().field("ColorModulator").offset);
        assertEquals(144, out.layout().field("ScreenSize").offset);
        assertEquals(160, out.layout().size());
    }

    @Test
    void multiDeclUniformWarnsAndDrops() {
        String vsh = VSH.replace("uniform mat4 ProjMat;",
                "uniform mat4 ProjMat, FooBar;");
        List<String> w = new ArrayList<>();
        PomGlslTransform.Out out = PomGlslTransform.transform(vsh, FSH, spec(), w);
        assertFalse(w.isEmpty());
        assertTrue(out.vsh().contains("// pom-ubox-multi:"));
    }
}
