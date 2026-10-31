package com.pixelonmetal.shader;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * I-17 GL_COLOR_LOGIC_OP 仿真——framebuffer fetch 变体生成。
 *
 * 背景：vanilla `gui_text_highlight`（EditBox 选择高亮）透明度分片是
 * TRANSLUCENT_TRANSPARENCY（SRC_ALPHA/1-SRC_ALPHA，顶点色 alpha=1.0），
 * 真正的"反相高亮"来自 ColorLogicStateShard.OR_REVERSE_COLOR_LOGIC——
 * glEnable(GL_COLOR_LOGIC_OP) + glLogicOp(GL_OR_REVERSE)：dst' = src | ~dst。
 * Metal 公开 API 无逻辑操作码 → 渲染成不透明纯蓝（I-15 用户实证）。
 *
 * 仿真路径：Apple Silicon 支持 fragment shader framebuffer fetch——
 * `float4 dst [[color(0)]]` 入参读到写入前的帧缓冲值，在片元内精确算
 * `src | ~dst`（8bit 量化域，与 GL 定点语义对齐）。GL 语义下逻辑操作码
 * 发生在 blend 之后：srcAlpha=1 时 blend 结果即 src，本实现直接对 src 施算
 * （唯一已知用户即此形；若 logicOp 与半透明 blend 并存会偏离——draw 侧记
 *  logicOp.blend 计数兜底）。
 *
 * FLAG(私有API)：MTLRenderPipelineDescriptor 存在未公开 logicOperation 选择子
 * （ANGLE/Epic 曾用）可在管线态原生实现 GL 逻辑操作码——非公开=审核/稳定性
 * 风险不可采纳，此处走 framebuffer fetch 公开等价物。若 Apple 未来公开
 * `logicOperation` 属性，可替换为 pipeline 态直通并删除本变换。
 */
public final class PomLogicOp {
    private PomLogicOp() {}

    // GL 逻辑操作码枚举（glLogicOp 参数）
    public static final int GL_CLEAR = 0x1500, GL_AND = 0x1501, GL_AND_REVERSE = 0x1502,
            GL_COPY = 0x1503, GL_AND_INVERTED = 0x1504, GL_NOOP = 0x1505,
            GL_XOR = 0x1506, GL_OR = 0x1507, GL_NOR = 0x1508, GL_EQUIV = 0x1509,
            GL_INVERT = 0x150A, GL_OR_REVERSE = 0x150B, GL_COPY_INVERTED = 0x150C,
            GL_OR_INVERTED = 0x150D, GL_NAND = 0x150E, GL_SET = 0x150F;

    private static final Pattern FRAG_COLOR_MEMBER =
            Pattern.compile("float4\\s+(\\w+)\\s*\\[\\[color\\(0\\)\\]\\]");

    /** op → MSL uint4 表达式（a=src、b=dst 量化 uint4∈[0,255]）。未知 op 返 null。
     *  GL 逻辑操作码在定点色精度（8bit）域求值——`~x` 必须取反在 8bit 内
     *  （`x^0xFF`），MSL uint4 的 `~` 是 32bit 全反会溢出成白（I-17 实证）。 */
    static String expr(int op) {
        return switch (op) {
            case GL_CLEAR -> "uint4(0u)";
            case GL_AND -> "(a & b)";
            case GL_AND_REVERSE -> "(a & (b ^ uint4(255u)))";
            case GL_COPY -> "a";
            case GL_AND_INVERTED -> "((a ^ uint4(255u)) & b)";
            case GL_NOOP -> "b";
            case GL_XOR -> "(a ^ b)";
            case GL_OR -> "(a | b)";
            case GL_NOR -> "((a | b) ^ uint4(255u))";
            case GL_EQUIV -> "(a ^ b ^ uint4(255u))";
            case GL_INVERT -> "(b ^ uint4(255u))";
            case GL_OR_REVERSE -> "(a | (b ^ uint4(255u)))";
            case GL_COPY_INVERTED -> "(a ^ uint4(255u))";
            case GL_OR_INVERTED -> "((a ^ uint4(255u)) | b)";
            case GL_NAND -> "((a & b) ^ uint4(255u))";
            case GL_SET -> "uint4(255u)";
            default -> null;
        };
    }

    /**
     * 生成 framebuffer-fetch 逻辑操作码变体 MSL：
     *   1) main0( 签名尾插 `, float4 pom_dst [[color(0)]]`（读入写入前帧值）；
     *   2) 末位 `return <var>;` 前插 `<var>.<color0字段> = pom_logic_op(..., pom_dst);`；
     *   3) fragment 前定义 pom_logic_op 助手（GL 定点 8bit 量化域）。
     * @return 变体 MSL；结构不合（无 main0/无唯一 color(0) 输出成员）返 null
     */
    public static String variantMsl(String msl, int op) {
        String e = expr(op);
        if (e == null) return null;
        Matcher cm = FRAG_COLOR_MEMBER.matcher(msl);
        String colorField = null;
        while (cm.find()) {
            if (colorField != null) return null; // 多 color(0) 成员——超出本变换假设
            colorField = cm.group(1);
        }
        if (colorField == null) return null;
        int fragIdx = msl.indexOf("fragment ");
        if (fragIdx < 0) return null;
        int sig = msl.indexOf("main0(", fragIdx);
        if (sig < 0) return null;
        int sigEnd = matchParen(msl, sig + "main0".length());
        if (sigEnd < 0) return null;
        // 末位 return <var>;
        int retIdx = msl.lastIndexOf("return ");
        if (retIdx < 0) return null;
        int varStart = retIdx + "return ".length();
        int varEnd = msl.indexOf(';', varStart);
        if (varEnd < 0) return null;
        String outVar = msl.substring(varStart, varEnd).trim();
        if (outVar.isEmpty() || retIdx < sigEnd) return null;

        String helper = "static inline float4 pom_logic_op(float4 s, float4 d)\n"
                + "{\n"
                + "    uint4 a = uint4(clamp(s, float4(0.0), float4(1.0)) * 255.0 + 0.5);\n"
                + "    uint4 b = uint4(clamp(d, float4(0.0), float4(1.0)) * 255.0 + 0.5);\n"
                + "    uint4 r = " + e + ";\n"
                + "    return float4(r) / 255.0;\n"
                + "}\n\n";

        StringBuilder sb = new StringBuilder(msl.length() + 512);
        sb.append(msl, 0, fragIdx);
        sb.append(helper);
        sb.append(msl, fragIdx, sigEnd);
        sb.append(", float4 pom_dst [[color(0)]]");
        sb.append(msl, sigEnd, retIdx);
        sb.append(outVar).append('.').append(colorField)
                .append(" = pom_logic_op(").append(outVar).append('.')
                .append(colorField).append(", pom_dst);\n    ");
        sb.append(msl, retIdx, msl.length());
        return sb.toString();
    }

    /** `(` 起点的配对 `)` 下标（签名内含 [[sampler(0)]] 等嵌套括号）。 */
    private static int matchParen(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        return -1;
    }
}
