package com.pixelonmetal.shader;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * I-12/I-13/I-14 回归网：实机 SHADERC_FAIL 清单的四个失败类，
 * 每个用最小内联 GLSL 固化（真实 shader 复现见开发期 /tmp 复现）。
 *   类1 bool×int   —— CCL/BC `uniform bool` × json `type:"int"`（contrib_base 等）
 *   类2 // 注释漏判 —— codeOf 丢前缀致 uniform/io 直出（reactor_beam、mahoutsukai）
 *   类3 sampler 系  —— usampler/isampler 前缀族 + json int 上传格式 + 命名块 binding（monitor_tbo）
 *   类4 内建遮蔽    —— 用户自定义 mod() 等重载内建函数（voidscape voidsky 系）
 */
class PomGlslRegressionTest {

    private static List<PomUboLayout.Spec> specs(Object[][] kv) {
        List<PomUboLayout.Spec> s = new ArrayList<>();
        for (Object[] k : kv) s.add(PomUboLayout.Spec.fromJson(
                (String) k[0], (String) k[1], (Integer) k[2]));
        return s;
    }

    private static PomGlslTransform.Spec spec(List<PomUboLayout.Spec> fields,
                                            List<String> samplers, List<String> attribs) {
        return new PomGlslTransform.Spec(fields, samplers, attribs);
    }

    /** I-13：`uniform int X; // comment` —— `//` 截断不得丢前缀，否则 uniform 直出漏网。 */
    @Test
    void trailingCommentUniformCollected() {
        String fsh = """
                #version 150
                uniform float Startup;
                uniform int Type; //0 input, 1 output, 2 injector
                out vec4 fragColor;
                void main() { fragColor = vec4(Type == 0 ? Startup : 0.0); }
                """;
        PomGlslTransform.Out out = PomGlslTransform.transform("", fsh,
                spec(specs(new Object[][]{{"Startup", "float", 1}, {"Type", "int", 1}}),
                        List.of(), List.of()), new ArrayList<>());
        assertTrue(out.fsh().contains("// pom-ubox: uniform int Type;"),
                () -> "Type 行未被注释:\n" + out.fsh());
        assertFalse(out.fsh().contains("\nuniform int Type;"),
                () -> "uniform 直出漏网:\n" + out.fsh());
        assertNotNull(PomShaderChain.compile(out.fsh(), false, "tc.fsh", out.fBinds()));
    }

    /** I-13 同族：`in vec2 x; // comment` —— io 声明行尾注释不得跳过 location 注入。 */
    @Test
    void trailingCommentIoGetsLocation() {
        String vsh = """
                #version 150
                in vec3 Position; // vertex
                void main() { gl_Position = vec4(Position, 1.0); }
                """;
        PomGlslTransform.Out out = PomGlslTransform.transform(vsh, "",
                spec(List.of(), List.of(), List.of("Position")), new ArrayList<>());
        assertTrue(out.vsh().contains("layout(location = 0) in vec3 Position;"),
                () -> "io 未注入 location:\n" + out.vsh());
    }

    /** I-14a：`uniform usamplerBuffer Tbo` + json `int` —— spec 剔除，声明走 sampler 绑定。 */
    @Test
    void usamplerOverridesJsonInt() {
        String fsh = """
                #version 150
                uniform sampler2D Sampler0;
                uniform usamplerBuffer Tbo;
                out vec4 fragColor;
                void main() { fragColor = vec4(float(texelFetch(Tbo, 0).r)); }
                """;
        PomGlslTransform.Out out = PomGlslTransform.transform("", fsh,
                spec(specs(new Object[][]{{"Tbo", "int", 1}}), List.of("Sampler0"), List.of()),
                new ArrayList<>());
        assertTrue(out.fsh().contains("layout(binding = 2) uniform usamplerBuffer Tbo;"),
                () -> "Tbo 未走 sampler 绑定:\n" + out.fsh());
        assertFalse(out.layout() != null && out.layout().blockDecl().contains("Tbo"),
                () -> "Tbo 残留 UBO 成员:\n" + (out.layout() != null ? out.layout().blockDecl() : "<null>"));
        assertNotNull(PomShaderChain.compile(out.fsh(), false, "tbo.fsh", out.fBinds()));
    }

    /** I-14b：具名 `layout(std140) uniform X {` 无 binding → 注入，不撞 PomUniforms(0)/sampler。 */
    @Test
    void namedBlockGetsBinding() {
        String fsh = """
                #version 150
                layout(std140) uniform MonitorData {
                    vec3 Palette[16];
                    int Width;
                };
                out vec4 fragColor;
                void main() { fragColor = vec4(Palette[0], Width); }
                """;
        PomGlslTransform.Out out = PomGlslTransform.transform("", fsh,
                spec(List.of(), List.of(), List.of()), new ArrayList<>());
        assertTrue(out.fsh().contains("layout(std140, binding = 64) uniform MonitorData {"),
                () -> "命名块未注 binding:\n" + out.fsh());
        assertNotNull(PomShaderChain.compile(out.fsh(), false, "nb.fsh", out.fBinds()));
    }

    /** I-14c：用户 `float mod(float,float)` 遮蔽内建 → #define 改名，定义+调用统一定向。 */
    @Test
    void builtinShadowFnRenamed() {
        String fsh = """
                #version 150
                float mod(float a, float b) { return a - (b * floor(a/b)); }
                out vec4 fragColor;
                void main() { fragColor = vec4(mod(3.0, 2.0)); }
                """;
        List<String> w = new ArrayList<>();
        PomGlslTransform.Out out = PomGlslTransform.transform("", fsh,
                spec(List.of(), List.of(), List.of()), w);
        assertTrue(out.fsh().contains("#define mod pom_mod"),
                () -> "未发 #define:\n" + out.fsh());
        assertNotNull(PomShaderChain.compile(out.fsh(), false, "shadow.fsh", out.fBinds()),
                () -> "遮蔽 fn 编译失败:\n" + out.fsh());
    }
}
