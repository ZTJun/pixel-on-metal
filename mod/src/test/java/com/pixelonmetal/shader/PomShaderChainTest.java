package com.pixelonmetal.shader;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端链验证：变换后 GLSL → shaderc SPIR-V → spvc MSL。
 * natives（lwjgl-shaderc/spvc macos-arm64）在 test classpath 由 LWJGL 自动抽取加载；
 * lib/fn 物化需桥 READY——测试环境 UNINIT 返 0，不触发。
 */
class PomShaderChainTest {

    private static final String VSH = """
            #version 150
            in vec3 Position;
            in vec4 Color;
            uniform mat4 ModelViewMat;
            uniform mat4 ProjMat;
            uniform vec3 ChunkOffset;
            out vec4 vertexColor;
            void main() {
                vec3 pos = Position + ChunkOffset;
                gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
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
        List<PomUboLayout.Spec> s = new ArrayList<>();
        s.add(PomUboLayout.Spec.fromJson("ModelViewMat", "matrix4x4", 16));
        s.add(PomUboLayout.Spec.fromJson("ProjMat", "matrix4x4", 16));
        s.add(PomUboLayout.Spec.fromJson("ChunkOffset", "float", 3));
        s.add(PomUboLayout.Spec.fromJson("ColorModulator", "float", 4));
        return new PomGlslTransform.Spec(s, List.of("Sampler0"),
                List.of("Position", "Color", "UV0", "Normal"));
    }

    @Test
    void fullChainProducesMsl() {
        List<String> w = new ArrayList<>();
        PomGlslTransform.Out out = PomGlslTransform.transform(VSH, FSH, spec(), w);
        PomShaderChain.Stage vs = PomShaderChain.compile(out.vsh(), true, "test.vsh", out.vBinds());
        PomShaderChain.Stage fs = PomShaderChain.compile(out.fsh(), false, "test.fsh", out.fBinds());
        assertNotNull(vs, "vertex stage compile failed");
        assertNotNull(fs, "fragment stage compile failed");

        // MSL 形态校验：入口 main0、UBO 在 buffer(29)、sampler0 在 texture(0)/sampler(0)
        assertTrue(vs.msl.contains("main0"), () -> "vsh msl:\n" + vs.msl);
        assertTrue(vs.msl.contains("buffer(29)"), () -> "vsh msl:\n" + vs.msl);
        assertTrue(fs.msl.contains("main0"), () -> "fsh msl:\n" + fs.msl);
        assertTrue(fs.msl.contains("texture(0)"), () -> "fsh msl:\n" + fs.msl);
        assertTrue(fs.msl.contains("sampler(0)"), () -> "fsh msl:\n" + fs.msl);

        // 桥未 READY → 物化返 0（不崩）
        assertEquals(0, vs.function());

        // 缓存命中：同 GLSL 再编译返同一 Stage
        assertSame(vs, PomShaderChain.compile(out.vsh(), true, "test.vsh", out.vBinds()));
        PomShaderChain.release(vs);
        PomShaderChain.release(vs);
        PomShaderChain.release(fs);
    }

    /**
     * I-12：GLSL `uniform bool` × JSON `type:"int"`——CCL/BC 惯例（bool uniform
     * 底层 int 槽，json type 只描述上传格式）。transform 必须用 GLSL 声明类型
     * 进 UBO 块，否则 `if(bool)` 读 int → shaderc "boolean expression expected"。
     */
    @Test
    void glslBoolOverridesJsonInt() {
        String vsh = """
                #version 150
                in vec3 Position;
                uniform bool Flag;
                uniform mat4 ProjMat;
                void main() {
                    gl_Position = ProjMat * vec4(Position, 1.0);
                    if (Flag) { gl_Position.x += 1.0; }
                }
                """;
        List<PomUboLayout.Spec> s = new ArrayList<>();
        s.add(PomUboLayout.Spec.fromJson("Flag", "int", 1));      // JSON 写 int——与 bool 声明冲突
        s.add(PomUboLayout.Spec.fromJson("ProjMat", "matrix4x4", 16));
        PomGlslTransform.Spec spec = new PomGlslTransform.Spec(s, List.of(), List.of("Position"));

        List<String> w = new ArrayList<>();
        PomGlslTransform.Out out = PomGlslTransform.transform(vsh, "", spec, w);
        assertTrue(out.vsh().contains("bool Flag"), () -> "UBO 未按 GLSL 声明 bool:\n" + out.vsh());
        PomShaderChain.Stage vs = PomShaderChain.compile(out.vsh(), true, "booltest.vsh", out.vBinds());
        assertNotNull(vs, "bool uniform compile failed");
    }

    @Test
    void badGlslFailsCleanly() {
        PomShaderChain.Stage s = PomShaderChain.compile(
                "#version 450\nvoid main() { broken_syntax !! }", true, "bad.vsh",
                List.of(new PomGlslTransform.ResBind(0, 29, 29, 29)));
        assertNull(s);
    }
}
