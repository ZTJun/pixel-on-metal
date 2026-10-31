package com.pixelonmetal.shader;

import com.mojang.blaze3d.shaders.Uniform;
import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.diag.PomState;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceProvider;
import org.apache.commons.io.IOUtils;

import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * program 注册表（方案 A 的 Java 侧粘合）：
 * ShaderInstance ctor RETURN → build()：重读 vsh/fsh 源（moj_import 自内联，同 vanilla ehq 语义），
 * Uniform 对象 (name/type/count) → std140 Spec（布局单源），transform→chain→登记 BY_ID(glProgramId)。
 * apply() → pack()：遍历 uniforms 把值 buffer 装箱进 shadow（时机②，省逐 uniform GL 调用）。
 * glGetUniformLocation → uniformLocation()：sampler→unit、布局命中→offset、未命中→-1。
 * close() → release()：Stage 引用 -1、shadow 释放、BY_ID 摘除。
 */
public final class PomPrograms {
    private PomPrograms() {}

    private static final Map<Integer, PomProgram> BY_ID = new HashMap<>();

    public static PomProgram get(int glProgramId) { return BY_ID.get(glProgramId); }

    /**
     * ctor 编译门控：metalActive 且桥非 FAILED。
     * 关键时序——ShaderInstance 创建早于首帧（bridge UNINIT / layer 未 attach 也要编译，
     * lib/fn 物化由 Stage 懒到 READY；spec 风险7）。gl/FAILED 不编译。
     */
    public static boolean shouldCompile() {
        return com.pixelonmetal.PomConfig.current().metalActive()
                && PomBridge.state() != PomBridge.State.FAILED;
    }

    /**
     * ctor RETURN 全链构建。attribOrder 必传 VertexFormat.getElementAttributeNames()
     * （vanilla 绑定循环用该序——JSON attributes[] 仅校验，见 fki ctor）；
     * post 链（EffectInstance/fjn）传 JSON attributes[] 兜底 ["Position"]。
     * shaderDir："shaders/core/"（ShaderInstance）或 "shaders/program/"（EffectInstance）——
     * P1d：post 源在 program/ 目录，与 core 分开（P1c 审计后补参数位）。
     */
    public static synchronized void build(ResourceProvider provider, String shaderName, int glProgramId,
                                          List<String> samplerNames, List<Uniform> uniforms,
                                          String vshName, String fshName, List<String> attribOrder,
                                          String shaderDir) {
        try {
            List<String> warnings = new ArrayList<>();
            List<PomUboLayout.Spec> specs = new ArrayList<>(uniforms.size());
            for (Uniform u : uniforms) {
                PomUboLayout.Spec s = specOf(u.getName(), u.getType(), u.getCount());
                if (s == null) {
                    warnings.add("uniform " + u.getName() + " type=" + u.getType() + " unmapped");
                } else {
                    specs.add(s);
                }
            }
            // 命名空间回退：CCL/BC 系 Program.name 可能是裸名（去掉 modid:），
            // 裸名按 shader 实例自身命名空间解析（Forge 语义一致面——DE P2-I8 二层修复）
            String instNs = shaderName.indexOf(':') > 0 ? shaderName.substring(0, shaderName.indexOf(':')) : null;
            String vsh = readGlsl(provider, vshName, ".vsh", warnings, shaderDir, instNs);
            String fsh = readGlsl(provider, fshName, ".fsh", warnings, shaderDir, instNs);
            if (vsh == null || fsh == null) {
                PomState.markKV("SHADER_BUILD_FAIL", shaderName + " source-missing v=" + vshName + " f=" + fshName);
                return;
            }
            PomGlslTransform.Out out = PomGlslTransform.transform(vsh, fsh,
                    new PomGlslTransform.Spec(specs, samplerNames, attribOrder), warnings);
            PomShaderChain.Stage vs = PomShaderChain.compile(out.vsh(), true, vshName + ".vsh", out.vBinds());
            PomShaderChain.Stage fs = PomShaderChain.compile(out.fsh(), false, fshName + ".fsh", out.fBinds());
            if (vs == null || fs == null) {
                PomShaderChain.release(vs);
                PomShaderChain.release(fs);
                return; // SHADERC/SPVC_FAIL 已记
            }
            PomUboShadow shadow = out.layout() != null ? new PomUboShadow(out.layout()) : null;
            BY_ID.put(glProgramId, new PomProgram(shaderName, glProgramId, vs, fs,
                    out.layout(), out.samplerUnit(), out.attribLoc(), shadow));
            // P1c 诊断：MSL 落盘（顶点输入约定核查用）
            try {
                java.nio.file.Path dir = java.nio.file.Path.of("pom-dump", "msl");
                java.nio.file.Files.createDirectories(dir);
                java.nio.file.Files.writeString(dir.resolve(shaderName + ".vsh.msl"), vs.msl);
                java.nio.file.Files.writeString(dir.resolve(shaderName + ".fsh.msl"), fs.msl);
            } catch (Throwable ignored) {}
            PomState.markKV("SHADER_BUILD", shaderName + " prog=" + glProgramId
                    + (warnings.isEmpty() ? "" : " warnings=" + warnings));
        } catch (Throwable t) {
            PomState.markKV("SHADER_BUILD_FAIL", shaderName + " " + t);
        }
    }

    /** apply() 装箱：遍历 Uniform 值 buffer → shadow（时机②；GL uniform 调用已被 facade 吞）。
     *  CCL CCUniform 显式拒 getIntBuffer/getFloatBuffer（NotImplementedException）——
     *  值存于私有 cache 数组：反射取之（DE tool_* 系 SHADER_PACK_FAIL 根因）。 */
    public static void pack(int glProgramId, List<Uniform> uniforms) {
        com.pixelonmetal.diag.PomHot.hit("uboPack");
        PomProgram p = BY_ID.get(glProgramId);
        if (p == null || p.shadow() == null) return;
        PomUboShadow sh = p.shadow();
        for (Uniform u : uniforms) {
            boolean intKind = u.getType() <= 3; // UT_INT1..4 = 0..3
            try {
                sh.write(u.getName(), intKind ? u.getIntBuffer() : null,
                        intKind ? null : u.getFloatBuffer(), intKind);
            } catch (Throwable ignored) {
                packFromCache(sh, u);            // CCUniform：buffer 接口抛 TODO
            }
        }
    }

    // CCL UniformEntry 私有字段（cache: int[]/float[]/double[]，transpose: boolean）
    private static java.lang.reflect.Field CC_CACHE, CC_TRANSPOSE;
    private static boolean ccFieldsTried;

    private static void packFromCache(PomUboShadow sh, Uniform u) {
        try {
            if (!ccFieldsTried) {
                ccFieldsTried = true;
                Class<?> c = u.getClass();
                while (c != null && c != Uniform.class && CC_CACHE == null) {
                    try { CC_CACHE = c.getDeclaredField("cache"); } catch (NoSuchFieldException ignored) {}
                    try { CC_TRANSPOSE = c.getDeclaredField("transpose"); } catch (NoSuchFieldException ignored) {}
                    c = c.getSuperclass();
                }
                if (CC_CACHE != null) CC_CACHE.setAccessible(true);
                if (CC_TRANSPOSE != null) CC_TRANSPOSE.setAccessible(true);
            }
            if (CC_CACHE == null) return;
            Object cache = CC_CACHE.get(u);
            boolean tr = CC_TRANSPOSE != null && CC_TRANSPOSE.getBoolean(u);
            if (cache instanceof int[] ia) {
                sh.writeInts(u.getName(), ia);
            } else if (cache instanceof float[] fa) {
                sh.writeFloats(u.getName(), tr ? transpose(fa, sh, u.getName()) : fa);
            } else if (cache instanceof double[] da) {
                float[] fa = new float[da.length];
                for (int i = 0; i < da.length; i++) fa[i] = (float) da[i];
                sh.writeFloats(u.getName(), tr ? transpose(fa, sh, u.getName()) : fa);
            }
        } catch (Throwable ignored) {}
    }

    /** transpose=true 的 cache 是行主序——std140 列主序装箱需逐矩阵转置。
     *  matCxR：C=cols 列 R=colFloats 行；行主序 in[r*C+c] → 列主序 out[c*R+r]。 */
    private static float[] transpose(float[] src, PomUboShadow sh, String name) {
        PomUboLayout.Field f = sh.layout().field(name);
        if (f == null || f.cols <= 1) return src;
        int cols = f.cols, rows = f.colFloats, n = cols * rows;
        if (src.length % n != 0) return src;
        float[] out = new float[src.length];
        for (int m = 0; m < src.length; m += n)
            for (int r = 0; r < rows; r++)
                for (int c = 0; c < cols; c++)
                    out[m + c * rows + r] = src[m + r * cols + c];
        return out;
    }

    /** draw 路径挂点：currentProgram 的 shadow 下发到 enc（P1c 起消费；enc=0 静默跳过）。 */
    public static boolean flush(int glProgramId, long enc) {
        PomProgram p = BY_ID.get(glProgramId);
        return p != null && p.shadow() != null && p.shadow().flush(enc);
    }

    /** glGetUniformLocation 语义：sampler→unit；布局命中→std140 offset；未命中→-1。 */
    public static int uniformLocation(int glProgramId, String name) {
        PomProgram p = BY_ID.get(glProgramId);
        if (p == null) return -1;
        Integer unit = p.samplerLocation(name);
        if (unit != null) return unit;
        return p.uniformLocation(name);
    }

    /** ShaderInstance.close → 释放 Stage 引用 + shadow + 摘表。 */
    public static synchronized void release(int glProgramId) {
        PomProgram p = BY_ID.remove(glProgramId);
        if (p != null) p.release();
    }

    /** Uniform (type,count) → 布局 Spec；type 编码 UT_INT1..UT_MAT4 = 0..10。 */
    private static PomUboLayout.Spec specOf(String name, int type, int count) {
        return switch (type) {
            case 0, 1, 2, 3 -> PomUboLayout.Spec.fromJson(name, "int", count);
            case 4, 5, 6, 7 -> PomUboLayout.Spec.fromJson(name, "float", count);
            case 8 -> PomUboLayout.Spec.fromJson(name, "matrix2x2", count);
            case 9 -> PomUboLayout.Spec.fromJson(name, "matrix3x3", count);
            case 10 -> PomUboLayout.Spec.fromJson(name, "matrix4x4", count);
            default -> null;
        };
    }

    // ---- moj_import 自内联（Forge 47 getShaderImportLocation + vanilla ehq 前缀链语义）----
    // 解析模型照抄 ehq.a/fki.a：
    //   s1Dir = 顶层源文件目录（Forge hook 的 basePath=s1，全链不变）；
    //   prefix = ehq 递归第三参——quoted 链累积「未解析合并名」的目录段（v.a($$11)），
    //            angle 内嵌一律重置 ""——故 angle 文件里的 quoted 回到 s1Dir 根解析，
    //            而非相对 include 文件自身目录（I-4 修正点）；
    //   quoted "x" → normalize(s1Dir + prefix + path)；angle <x> → shaders/include/ + path；
    //   ns 取自 importName 自身（ForgeHook）；seen 键 = 解析后 ns:path（=importedPaths.add
    //   的 resourcelocation.toString() 等价物）；缺失 → #error 内联（vanilla 同，loud）；
    //   重复 → /*#moj_import ...*/ 占位注释（vanilla ehq 产物，惰性无害）。
    private static final Pattern RE_IMPORT =
            Pattern.compile("#\\h*moj_import\\h*(?:\"([^\"]+)\"|<([^>]+)>)");
    private static final Pattern STRIP_VERSION =
            Pattern.compile("(?m)^\\h*#\\h*version\\h*\\d+[^\\v]*");

    /** shader 文件名（JSON vertex/fragment 值，可带 ns:）→ ns:<shaderDir><path>.vsh 读取+内联。
     *  @param instNs 实例命名空间回退——名字无 ":" 时用之（CCL Program 裸名场景） */
    private static String readGlsl(ResourceProvider provider, String shaderFile, String ext,
                                   List<String> warnings, String shaderDir, String instNs) {
        ResourceLocation name = ResourceLocation.tryParse(shaderFile);
        if (name == null) {
            warnings.add("bad shader name " + shaderFile);
            return null;
        }
        // CCL 形态：Program.name 是完整资源路径——ns 带 "ccl__" 前缀、
        // path 本身已是 shaders/core/....vsh 全路径（DE 审计实证）。
        // 此时 path 原样使用、ns 剥 ccl__ 前缀，不再拼 shaderDir/ext。
        boolean cclPath = name.getPath().endsWith(ext);
        String fileNs = name.getNamespace().startsWith("ccl__")
                ? name.getNamespace().substring(5) : name.getNamespace();
        String path = cclPath ? name.getPath() : shaderDir + name.getPath() + ext;
        String src = readText(provider, fileNs, path);
        if (src == null && instNs != null && shaderFile.indexOf(':') < 0) {
            src = readText(provider, instNs, path);  // 裸名→实例 ns 回退
        }
        if (src == null) {
            warnings.add("missing " + fileNs + ":" + path);
            return null;
        }
        return inlineImports((ns, p) -> readText(provider, ns, p), src,
                dirOf(path), "", new HashSet<>(), warnings);
    }

    /**
     * 内联主循环（包内可见=单测 seam）：reader(ns,path)→源文本（null=缺失）。
     * @param s1Dir  顶层源文件目录（s1，恒定）
     * @param prefix ehq 递归前缀（仅 quoted 链累积，angle 重置）
     */
    static String inlineImports(BiFunction<String, String, String> reader, String src,
                                String s1Dir, String prefix,
                                Set<String> seen, List<String> warnings) {
        String[] lines = src.split("\n", -1);
        StringBuilder out = new StringBuilder(src.length() * 2);
        for (String line : lines) {
            // vanilla 行注释守卫：// 开头行不参与 import 匹配（shader-audit S-缺项；
            // 否则 `// #moj_import "x"` 注释行会被误内联展开）
            if (line.stripLeading().startsWith("//")) {
                out.append(line).append('\n');
                continue;
            }
            Matcher m = RE_IMPORT.matcher(line);
            if (!m.find()) {
                out.append(line).append('\n');
                continue;
            }
            boolean quoted = m.group(1) != null;
            String name = quoted ? m.group(1) : m.group(2);
            // 合并名=递归前缀+本次名（ehq $$11 = $$2 + $$8——quoted/angle 同加前缀；
            // angle 解析时前缀落进 include 根下，quoted 落进 s1Dir 根下）
            String combined = prefix + name;
            ResourceLocation rl = ResourceLocation.tryParse(combined);
            if (rl == null) {
                out.append("#error bad import ").append(combined).append('\n');
                continue;
            }
            String path = normalize((quoted ? s1Dir : "shaders/include/") + rl.getPath());
            String key = rl.getNamespace() + ":" + path;
            if (!seen.add(key)) {
                // vanilla ehq：重复 import 不落 #error，写占位注释（$$15 用原始名；惰性）
                out.append("/*#moj_import ")
                        .append(quoted ? "\"" + name + "\"" : "<" + name + ">")
                        .append("*/").append('\n');
                continue;
            }
            String inc = reader.apply(rl.getNamespace(), path);
            if (inc == null) {
                warnings.add("missing import " + key);
                out.append("#error missing import ").append(combined).append('\n');
                continue;
            }
            // vanilla ehq：内嵌 chunk 的 #version 注释化（顶层版本由 transform 统一升到 450）
            String stripped = STRIP_VERSION.matcher(inc).replaceAll("/*$0*/");
            // 递归前缀：quoted=合并名目录段（v.a($$11)，未解析原始串）；angle=""（重置回 s1Dir 根）
            out.append(inlineImports(reader, stripped, s1Dir,
                    quoted ? dirOf(combined) : "", seen, warnings));
        }
        return out.toString();
    }

    private static String readText(ResourceProvider provider, String namespace, String path) {
        try (Reader r = provider.openAsReader(ResourceLocation.fromNamespaceAndPath(namespace, path))) {
            return IOUtils.toString(r);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String dirOf(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i + 1);
    }

    /** 简化 normalize：去 ./ 与 x/../（v.b 语义够本场景）。 */
    private static String normalize(String path) {
        String[] parts = path.split("/");
        List<String> out = new ArrayList<>(parts.length);
        for (String s : parts) {
            if (s.equals(".") || s.isEmpty()) continue;
            if (s.equals("..")) {
                if (!out.isEmpty()) out.remove(out.size() - 1);
                continue;
            }
            out.add(s);
        }
        return String.join("/", out);
    }
}
