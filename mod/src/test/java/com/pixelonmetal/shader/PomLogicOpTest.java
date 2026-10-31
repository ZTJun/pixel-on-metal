package com.pixelonmetal.shader;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * I-17 framebuffer-fetch 逻辑操作码变体的纯字符串变换测试。
 * 用例取自真实 SPVC 产出（pom-dump/msl/*.fsh.msl 的结构同形）。
 */
public class PomLogicOpTest {

    private static final String POSITION_COLOR_FSH = """
            #include <metal_stdlib>
            #include <simd/simd.h>

            using namespace metal;

            struct PomUniforms
            {
                float4x4 ModelViewMat;
                float4x4 ProjMat;
                float4 ColorModulator;
            };

            struct main0_out
            {
                float4 fragColor [[color(0)]];
            };

            struct main0_in
            {
                float4 vertexColor [[user(locn0)]];
            };

            fragment main0_out main0(main0_in in [[stage_in]], constant PomUniforms& _30 [[buffer(29)]])
            {
                main0_out out = {};
                float4 color = in.vertexColor;
                if (color.w == 0.0)
                {
                    discard_fragment();
                }
                out.fragColor = color * _30.ColorModulator;
                return out;
            }
            """;

    private static final String TEX_FSH =
            POSITION_COLOR_FSH.replace(
                    "constant PomUniforms& _30 [[buffer(29)]])",
                    "constant PomUniforms& _30 [[buffer(29)]], texture2d<float> Sampler0 [[texture(0)]], sampler Sampler0Smplr [[sampler(0)]])");

    @Test
    public void orReverseInjectsFetchAndApply() {
        String v = PomLogicOp.variantMsl(POSITION_COLOR_FSH, PomLogicOp.GL_OR_REVERSE);
        assertNotNull(v);
        assertTrue(v.contains("float4 pom_dst [[color(0)]]"));
        assertTrue(v.contains("out.fragColor = pom_logic_op(out.fragColor, pom_dst);"));
        assertTrue(v.contains("uint4 r = (a | (b ^ uint4(255u)));"));
        // 签名闭合：sampler/buffer 参数仍在
        assertTrue(v.contains("constant PomUniforms& _30 [[buffer(29)]], float4 pom_dst [[color(0)]])"));
    }

    @Test
    public void samplerParamsSurviveParenBalancedInsert() {
        // [[sampler(0)]] 嵌套括号不得截断签名扫描
        String v = PomLogicOp.variantMsl(TEX_FSH, PomLogicOp.GL_OR_REVERSE);
        assertNotNull(v);
        assertTrue(v.contains("sampler Sampler0Smplr [[sampler(0)]], float4 pom_dst [[color(0)]])"));
    }

    @Test
    public void allSixteenOpsHaveExpr() {
        for (int op = 0x1500; op <= 0x150F; op++) {
            assertNotNull("op " + Integer.toHexString(op), PomLogicOp.expr(op));
        }
        assertNull(PomLogicOp.expr(0x9999));
    }

    @Test
    public void malformedMslReturnsNull() {
        assertNull(PomLogicOp.variantMsl("struct main0_out { };", PomLogicOp.GL_OR_REVERSE));
        // 无 color(0) 输出成员
        assertNull(PomLogicOp.variantMsl(
                POSITION_COLOR_FSH.replace("float4 fragColor [[color(0)]];",
                        "float4 fragColor;"), PomLogicOp.GL_OR_REVERSE));
    }

    @Test
    public void unknownOpBails() {
        assertNull(PomLogicOp.variantMsl(POSITION_COLOR_FSH, 0x9999));
    }
}
