package com.pixelonmetal.shader;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GLSL 文本变换（uniform-strategies §3.1 / spec §2 R 节）：
 *   #version 150 → 450；
 *   非 sampler 散置 uniform 行删除 → 前置单一匿名 std140 块（成员原名注入作用域）；
 *   sampler uniform → layout(binding=1+unit)（unit=JSON samplers[] 序，→MSL texture/sampler 同 index）；
 *   vsh in → layout(location=VertexFormat 元素序)；stage IO（out/in/out）→ 同名 varying 配 location。
 * 输入源必须已过 #moj_import 内联（调用方用 vanilla GlslPreprocessor 语义处理）。
 * 行级处理 + 跨行块注释感知；一行多声明等失配形态记告警名单（可定位、不静默）。
 */
public final class PomGlslTransform {

    /** 编译规格：JSON uniforms 字段、sampler 名序（=纹理单元序）、vsh 属性名序（=location 序）。 */
    public record Spec(List<PomUboLayout.Spec> fields, List<String> samplers, List<String> attribs) {}

    /** binding→{mslBuffer, mslTexture, mslSampler}（R3：UBO=buffer(29)，sampler→texture/sampler 同 unit）。 */
    public record ResBind(int binding, int buf, int tex, int smp) {}

    /** 两阶段变换产物。 */
    public record Out(String vsh, String fsh, PomUboLayout layout,
                      Map<String, Integer> samplerUnit,    // name→纹理单元(=MSL index)
                      Map<String, Integer> attribLoc,      // vsh in 名→location
                      List<ResBind> vBinds, List<ResBind> fBinds) {}

    private static final Pattern RE_VERSION =
            Pattern.compile("^\\s*#version\\s+\\d+");
    private static final Pattern RE_UNIFORM =
            Pattern.compile("^\\s*uniform\\s+([A-Za-z_]\\w*)\\s+([A-Za-z_]\\w*)\\s*(\\[\\s*(\\d+)\\s*\\])?\\s*;");
    private static final Pattern RE_IO =
            Pattern.compile("^\\s*((?:(?:flat|smooth|centroid|noperspective|invariant)\\s+)*)"
                    + "(in|out)\\s+([A-Za-z_]\\w*)\\s+([A-Za-z_]\\w*)\\s*(\\[\\s*\\d+\\s*\\])?\\s*;");
    private static final Pattern RE_UNIFORM_MULTI =
            Pattern.compile("^\\s*uniform\\s+[A-Za-z_]\\w*\\s+[A-Za-z_]\\w*\\s*,");
    /** 具名 uniform block（CCL/CC 惯例 `layout(std140) uniform X {`）——Vulkan 强制 binding。 */
    private static final Pattern RE_UBLOCK =
            Pattern.compile("^\\s*layout\\s*\\(([^)]*)\\)\\s*uniform\\s+([A-Za-z_]\\w*)\\s*\\{");
    /** 用户自定义函数定义头（返回类型+名+左括号）——用于内建名遮蔽检测。 */
    private static final Pattern RE_FNDEF =
            Pattern.compile("^\\s*(float|vec[234]|ivec[234]|uvec[234]|bvec[234]|int|uint|bool"
                    + "|mat[234](?:x[234])?|void|sampler\\w*)\\s+([A-Za-z_]\\w*)\\s*\\(");
    /**
     * glslang Vulkan 路径对用户重载内建函数强制「精度限定一致」检查，
     * 任何参数精度写法都不过（lowp/highp 实测 FAIL）——唯一出口是改名。
     * voidscape `float mod(float,float)` 即此类（sky/entity/wings.fsh 全灭）。
     */
    private static final Set<String> BUILTIN_FN = Set.of(
            "radians", "degrees", "sin", "cos", "tan", "asin", "acos", "atan", "sinh", "cosh",
            "tanh", "asinh", "acosh", "atanh", "pow", "exp", "exp2", "log", "log2", "sqrt",
            "inversesqrt", "abs", "sign", "floor", "trunc", "round", "roundEven", "ceil",
            "fract", "mod", "modf", "min", "max", "clamp", "mix", "step", "smoothstep",
            "fma", "frexp", "ldexp", "length", "distance", "dot", "cross", "normalize",
            "faceforward", "reflect", "refract", "matrixCompMult", "outerProduct",
            "transpose", "determinant", "inverse", "lessThan", "lessThanEqual",
            "greaterThan", "greaterThanEqual", "equal", "notEqual", "not", "all", "any",
            "isnan", "isinf", "floatBitsToInt", "floatBitsToUint", "intBitsToFloat",
            "uintBitsToFloat", "uaddCarry", "usubBorrow", "umulExtended", "imulExtended",
            "bitfieldExtract", "bitfieldInsert", "bitfieldReverse", "bitCount", "findLSB",
            "findMSB", "textureSize", "textureQueryLod", "dFdx", "dFdy", "fwidth",
            "packUnorm2x16", "packSnorm2x16", "unpackUnorm2x16", "unpackSnorm2x16",
            "packHalf2x16", "unpackHalf2x16", "packDouble2x32", "unpackDouble2x32");
    /** 命名块 binding 起点——远在 sampler(1+N) 空间之上，防与自增 sampler 撞号。 */
    private static final int NAMED_BLOCK_BINDING = 64;
    /** 命名块 MSL buffer 槽起点（UBO 占 29，命名块 25 起逆序）。 */
    private static final int NAMED_BLOCK_MSL = 25;

    /** UBO 的 GLSL binding（→MSL buffer(29)，R3）。 */
    public static final int UBO_BINDING = 0;
    public static final int UBO_MSL_BUFFER = 29;

    /**
     * @param vshPre 顶点源（已内联 moj_import）
     * @param fshPre 片段源（已内联 moj_import）
     */
    public static Out transform(String vshPre, String fshPre, Spec spec, List<String> warnings) {
        // pass1：收集两阶段源里 JSON 之外的散置 uniform 声明（兜底并入块，无值源）
        List<PomUboLayout.Spec> specs = new ArrayList<>(spec.fields());
        collectExtras(vshPre, specs, warnings);
        collectExtras(fshPre, specs, warnings);
        // I-12：GLSL `uniform bool` × JSON `type:"int"`——bool uniform 底层 int 槽，
        // json type 只描述上传格式（CCL/BC 惯例）。成员类型以 GLSL 声明为准，
        // 否则 `if(name)` 读 int → glslang "boolean expression expected"（DE/CCL 全灭根因）。
        Map<String, String> declTypes = new LinkedHashMap<>();
        collectDeclTypes(vshPre, declTypes);
        collectDeclTypes(fshPre, declTypes);
        for (int i = specs.size() - 1; i >= 0; i--) {
            PomUboLayout.Spec s = specs.get(i);
            String dt = declTypes.get(s.name);
            if (dt == null) continue;
            // GLSL 声明为 sampler——json "int" 只是纹理单元号的上传格式
            // （CC monitor_tbo 的 Tbo=usamplerBuffer 惯例）；成员剔除，走 sampler 绑定路。
            if (dt.contains("sampler")) { specs.remove(i); continue; }
            if (!(dt.equals("bool") || dt.startsWith("bvec"))) continue;
            String want = switch (s.glslType) {
                case "int" -> "bool";
                case "ivec2" -> "bvec2";
                case "ivec3" -> "bvec3";
                case "ivec4" -> "bvec4";
                default -> null;
            };
            if (want != null) specs.set(i, PomUboLayout.Spec.fromGlsl(s.name, want, s.arrayLen));
        }
        PomUboLayout layout = PomUboLayout.build(specs);

        // sampler 名→unit（JSON 序）；vsh in 名→location（VertexFormat 元素序）
        Map<String, Integer> samplerUnit = new LinkedHashMap<>();
        for (int i = 0; i < spec.samplers().size(); i++) samplerUnit.put(spec.samplers().get(i), i);
        Map<String, Integer> attribLoc = new LinkedHashMap<>();
        for (int i = 0; i < spec.attribs().size(); i++) attribLoc.putIfAbsent(spec.attribs().get(i), i);

        List<ResBind> vBinds = new ArrayList<>();
        List<ResBind> fBinds = new ArrayList<>();
        ResBind ubo = new ResBind(UBO_BINDING, UBO_MSL_BUFFER, UBO_MSL_BUFFER, UBO_MSL_BUFFER);
        vBinds.add(ubo);
        fBinds.add(ubo);

        Map<String, Integer> varyingLoc = new HashMap<>();  // vsh out 名 → location（fs in 配对用）
        String vsrc = stage(vshPre, true, layout, samplerUnit, attribLoc, varyingLoc, vBinds, warnings);
        String fsrc = stage(fshPre, false, layout, samplerUnit, attribLoc, varyingLoc, fBinds, warnings);
        return new Out(vsrc, fsrc, layout, samplerUnit, attribLoc, vBinds, fBinds);
    }

    /** pass1：扫 uniform 声明行；specs 未列名的非 sampler 声明并入（保持出现序）。 */
    private static void collectExtras(String src, List<PomUboLayout.Spec> specs, List<String> warnings) {
        List<String> known = new ArrayList<>(specs.size());
        for (PomUboLayout.Spec s : specs) known.add(s.name);
        boolean[] inBlock = {false};
        for (String raw : src.split("\n", -1)) {
            // I-1：去注释后残留尾随空白会让全串 matches() 失败 → stripTrailing
            Matcher m = RE_UNIFORM.matcher(codeOf(raw, inBlock).stripTrailing());
            if (!m.matches()) continue;
            String type = m.group(1), name = m.group(2);
            if (type.contains("sampler") || known.contains(name)) continue;
            int arr = m.group(4) != null ? Integer.parseInt(m.group(4)) : 1;
            specs.add(PomUboLayout.Spec.fromGlsl(name, type, arr));
            known.add(name);
        }
    }

    /** I-12：记录两阶段源里全部 uniform 的 GLSL 声明类型（首声明胜，sampler 也收）。 */
    private static void collectDeclTypes(String src, Map<String, String> declTypes) {
        boolean[] inBlock = {false};
        for (String raw : src.split("\n", -1)) {
            Matcher m = RE_UNIFORM.matcher(codeOf(raw, inBlock).stripTrailing());
            if (!m.matches()) continue;
            declTypes.putIfAbsent(m.group(2), m.group(1));
        }
    }

    private static String stage(String src, boolean vertex, PomUboLayout layout,
                                Map<String, Integer> samplerUnit, Map<String, Integer> attribLoc,
                                Map<String, Integer> varyingLoc, List<ResBind> binds,
                                List<String> warnings) {
        String[] lines = src.split("\n", -1);
        StringBuilder out = new StringBuilder(src.length() + 512);
        boolean[] inBlock = {false};
        boolean versionDone = false;
        int[] autoLoc = {attribLoc.size()};       // 未知属性名自增 location
        int[] autoVary = {varyingLoc.size()};     // fs in 无 vsh out 配对时自增
        int fsOut = 0;
        int[] namedBlock = {0};                   // 本 stage 命名 uniform block 序号

        for (String raw : lines) {
            String code = codeOf(raw, inBlock).stripTrailing();

            if (!versionDone) {
                if (RE_VERSION.matcher(code).find()) {
                    out.append("#version 450\n");
                    if (layout != null) out.append(layout.blockDecl());
                    versionDone = true;
                } else {
                    out.append(raw).append('\n'); // version 前空白/注释原样保留
                }
                continue;
            }
            if (code.isBlank()) { out.append(raw).append('\n'); continue; }

            Matcher u = RE_UNIFORM.matcher(code);
            if (u.matches()) {
                String type = u.group(1), name = u.group(2);
                String arrSuffix = u.group(3) == null ? "" : u.group(3).replaceAll("\\s", "");
                if (type.contains("sampler")) {
                    Integer unit = samplerUnit.get(name);
                    if (unit == null) { unit = samplerUnit.size(); samplerUnit.put(name, unit); }
                    int binding = 1 + unit;
                    binds.add(new ResBind(binding, unit, unit, unit));
                    out.append("layout(binding = ").append(binding).append(") uniform ")
                            .append(type).append(' ').append(name).append(arrSuffix).append(";\n");
                } else {
                    out.append("// pom-ubox: ").append(code.trim()).append('\n');
                }
                continue;
            }
            if (RE_UNIFORM_MULTI.matcher(code).find()) {
                warnings.add("multi-decl uniform line dropped: " + code.trim());
                out.append("// pom-ubox-multi: ").append(code.trim()).append('\n');
                continue;
            }
            // 具名 uniform block：缺 binding → 注入（monitor_tbo MonitorData 类）。
            Matcher ub = RE_UBLOCK.matcher(code);
            if (ub.find() && !ub.group(1).contains("binding")) {
                int b = NAMED_BLOCK_BINDING + namedBlock[0];
                int msl = NAMED_BLOCK_MSL - namedBlock[0];
                namedBlock[0]++;
                binds.add(new ResBind(b, msl, msl, msl));
                out.append("layout(").append(ub.group(1)).append(", binding = ").append(b)
                        .append(") uniform ").append(ub.group(2)).append(" {\n");
                continue;
            }
            // 用户自定义函数遮蔽 GLSL 内建名（voidscape 自写 mod）——glslang Vulkan
            // 精度一致检查无解，只能改名：#define 前置，预处理期统一改名定义+后续调用。
            Matcher fn = RE_FNDEF.matcher(code);
            if (fn.find() && BUILTIN_FN.contains(fn.group(2))) {
                out.append("#define ").append(fn.group(2)).append(" pom_").append(fn.group(2)).append('\n');
                warnings.add("builtin-shadow fn " + fn.group(2) + " -> pom_" + fn.group(2));
                out.append(raw).append('\n');
                continue;
            }
            Matcher io = RE_IO.matcher(code);
            if (io.matches()) {
                String quals = io.group(1) == null ? "" : io.group(1);
                String dir = io.group(2), type = io.group(3), name = io.group(4);
                int loc;
                if (vertex && dir.equals("in")) {
                    loc = attribLoc.computeIfAbsent(name, k -> autoLoc[0]++);
                } else if (vertex) {                       // vsh out → varying 表
                    loc = varyingLoc.size();
                    varyingLoc.put(name, loc);
                } else if (dir.equals("out")) {            // fs out → color(N)
                    loc = fsOut++;
                } else {                                   // fs in → 配对 vsh out 名
                    loc = varyingLoc.computeIfAbsent(name, k -> autoVary[0]++);
                }
                out.append("layout(location = ").append(loc).append(") ")
                        .append(quals).append(dir).append(' ').append(type).append(' ').append(name).append(";\n");
                continue;
            }
            // Vulkan 合法化微调（spec R5）：GL 内建名 → Vulkan/SPIR-V 语义名
            // （rendertype_lines.vsh 用 gl_VertexID；instance 侧预防性同改）
            if (vertex && raw.indexOf("gl_") >= 0) {
                raw = raw.replaceAll("\\bgl_VertexID\\b", "gl_VertexIndex")
                        .replaceAll("\\bgl_InstanceID\\b", "gl_InstanceIndex");
            }
            out.append(raw).append('\n');
        }
        if (!versionDone) warnings.add("no #version directive found");
        return out.toString();
    }

    /** 剔除行内注释供正则匹配：块注释状态跨行由 state 数组维护（输出始终用原始行）。 */
    private static String codeOf(String line, boolean[] state) {
        StringBuilder sb = new StringBuilder(line.length());
        int i = 0;
        while (i < line.length()) {
            if (state[0]) {
                int c = line.indexOf("*/", i);
                if (c < 0) return sb.toString();
                i = c + 2;
                state[0] = false;
            } else {
                int o = line.indexOf("/*", i);
                int l = line.indexOf("//", i);
                // I-13：`//` 先于 `/*`（或无 `/*`）→ 行尾注释截断——必须先把注释前
                // 的代码段入 sb 再停；原实现直接 break 丢前缀，致带 // 注释的
                // uniform/io 声明整行漏判直出（reactor_beam Type / mahoutsukai）。
                if (l >= 0 && (o < 0 || l < o)) { sb.append(line, i, l); break; }
                if (o < 0) { sb.append(line, i, line.length()); i = line.length(); break; }
                sb.append(line, i, o);
                i = o + 2;
                state[0] = true;
            }
        }
        return sb.toString();
    }
}
