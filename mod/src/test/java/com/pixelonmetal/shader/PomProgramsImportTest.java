package com.pixelonmetal.shader;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #moj_import 内联语义单测（P1e：quoted 形式对照 vanilla ehq + Forge 47
 * getShaderImportLocation）：
 *   - <x>  → shaders/include/ 前缀根；
 *   - "x"  → s1Dir（顶层源目录）+ prefix 链；
 *   - prefix 链仅沿 quoted 层累积（合并名目录段），angle 层重置；
 *   - 重复 → /*#moj_import *​/ 占位注释；缺失 → #error；ns 取自 importName。
 * reader 用 Map 伪装 ResourceProvider，无 MC 运行时依赖（ResourceLocation
 * 为纯类，test classpath 已含 MC）。
 */
class PomProgramsImportTest {

    /** files 键 = "ns:path"（minecraft: 前缀须显式）。 */
    private static BiFunction<String, String, String> reader(Map<String, String> files) {
        return (ns, path) -> files.get(ns + ":" + path);
    }

    private static String inline(Map<String, String> files, String src, String s1Dir,
                                 List<String> warnings) {
        return PomPrograms.inlineImports(reader(files), src, s1Dir, "",
                new HashSet<>(), warnings);
    }

    private static Map<String, String> lib() {
        Map<String, String> f = new HashMap<>();
        f.put("minecraft:shaders/include/fog.glsl", "float fog() { return 1.0; }\n");
        f.put("minecraft:shaders/core/common.glsl", "float common() { return 2.0; }\n");
        f.put("minecraft:shaders/core/sub/util.glsl",
                "float util() { return 3.0; }\n#moj_import \"deep.glsl\"\n");
        f.put("minecraft:shaders/core/sub/deep.glsl", "float deep() { return 4.0; }\n");
        f.put("minecraft:shaders/include/nested.glsl",
                "float nested() { return 5.0; }\n#moj_import \"rootonly.glsl\"\n");
        f.put("minecraft:shaders/core/rootonly.glsl", "float root() { return 6.0; }\n");
        f.put("minecraft:shaders/include/sub/glslang_compat.glsl",
                "float ang() { return 7.0; }\n");
        f.put("minecraft:shaders/core/sub/inner.glsl",
                "float inner() { return 8.0; }\n#moj_import <sub/glslang_compat.glsl>\n");
        f.put("othermod:shaders/include/foreign.glsl", "float foreign() { return 9.0; }\n");
        return f;
    }

    @Test
    void angleImportResolvesToInclude() {
        List<String> w = new ArrayList<>();
        String out = inline(lib(), "#version 150\n#moj_import <fog.glsl>\n", "shaders/core/", w);
        assertTrue(out.contains("float fog()"), () -> "out:\n" + out);
        assertTrue(w.isEmpty(), () -> "warnings: " + w);
    }

    @Test
    void quotedImportResolvesUnderTopDir() {
        // 顶层 quoted → s1Dir 直拼（shaders/core/common.glsl）
        List<String> w = new ArrayList<>();
        String out = inline(lib(), "#version 150\n#moj_import \"common.glsl\"\n", "shaders/core/", w);
        assertTrue(out.contains("float common()"), () -> "out:\n" + out);
        assertTrue(w.isEmpty(), () -> "warnings: " + w);
    }

    @Test
    void quotedChainAccumulatesPrefix() {
        // "sub/util.glsl"（s1+sub/util.glsl）内的 "deep.glsl" → s1+sub/deep.glsl
        List<String> w = new ArrayList<>();
        String out = inline(lib(), "#moj_import \"sub/util.glsl\"\n", "shaders/core/", w);
        assertTrue(out.contains("float util()"), () -> "out:\n" + out);
        assertTrue(out.contains("float deep()"), () -> "out:\n" + out);
        assertTrue(w.isEmpty(), () -> "warnings: " + w);
    }

    @Test
    void quotedInsideAngleResolvesToTopDir() {
        // I-4 核心：angle 层内 quoted 回 s1Dir 根（vanilla ehq 前缀重置），
        // 不是 include 文件自身目录——shaders/include/nested.glsl 里的
        // "rootonly.glsl" → shaders/core/rootonly.glsl（非 shaders/include/）
        List<String> w = new ArrayList<>();
        String out = inline(lib(), "#moj_import <nested.glsl>\n", "shaders/core/", w);
        assertTrue(out.contains("float nested()"), () -> "out:\n" + out);
        assertTrue(out.contains("float root()"), () -> "out:\n" + out);
        assertTrue(w.isEmpty(), () -> "warnings: " + w);
    }

    @Test
    void angleInsideQuotedKeepsPrefixUnderIncludeRoot() {
        // quoted 层内 angle 也吃前缀链：inner.glsl（shaders/core/sub/）里的
        // <sub/glslang_compat.glsl> → 合并名 sub/sub/glslang_compat.glsl？否——
        // vanilla $$11="sub/"+"sub/glslang_compat.glsl" 落 include 根：
        // shaders/include/sub/sub/glslang_compat.glsl（不存在→#error）
        List<String> w = new ArrayList<>();
        String out = inline(lib(), "#moj_import \"sub/inner.glsl\"\n", "shaders/core/", w);
        assertTrue(out.contains("float inner()"), () -> "out:\n" + out);
        // sub/inner.glsl 内 <sub/glslang_compat.glsl> → include/sub/sub/... 缺失
        assertTrue(out.contains("#error missing import"), () -> "out:\n" + out);
        assertFalse(w.isEmpty());
    }

    @Test
    void angleInsideQuotedWithPrefixHitsWhenPathAccountsForIt() {
        // 同上一规则的正向形态：inner 内写 <glslang_compat.glsl>（合并名 sub/glslang_compat.glsl）
        // → shaders/include/sub/glslang_compat.glsl 命中
        Map<String, String> f = lib();
        f.put("minecraft:shaders/core/sub/inner2.glsl",
                "float inner2() { return 8.0; }\n#moj_import <glslang_compat.glsl>\n");
        List<String> w = new ArrayList<>();
        String out = inline(f, "#moj_import \"sub/inner2.glsl\"\n", "shaders/core/", w);
        assertTrue(out.contains("float ang()"), () -> "out:\n" + out);
        assertTrue(w.isEmpty(), () -> "warnings: " + w);
    }

    @Test
    void duplicateImportEmitsPlaceholderNotError() {
        List<String> w = new ArrayList<>();
        String out = inline(lib(),
                "#moj_import <fog.glsl>\n#moj_import <fog.glsl>\n", "shaders/core/", w);
        assertTrue(out.contains("float fog()"), () -> "out:\n" + out);
        assertTrue(out.contains("/*#moj_import <fog.glsl>*/"), () -> "out:\n" + out);
        assertFalse(out.contains("#error"), () -> "out:\n" + out);
        assertTrue(w.isEmpty(), () -> "warnings: " + w);
    }

    @Test
    void missingImportEmitsError() {
        List<String> w = new ArrayList<>();
        String out = inline(lib(), "#moj_import \"nothere.glsl\"\n", "shaders/core/", w);
        assertTrue(out.contains("#error missing import"), () -> "out:\n" + out);
        assertEquals(1, w.size());
        assertTrue(w.get(0).contains("minecraft:shaders/core/nothere.glsl"),
                () -> "warnings: " + w);
    }

    @Test
    void namespaceImportUsesOwnNamespace() {
        // <othermod:foreign.glsl> → ns=othermod, include 根拼接
        List<String> w = new ArrayList<>();
        String out = inline(lib(), "#moj_import <othermod:foreign.glsl>\n", "shaders/core/", w);
        assertTrue(out.contains("float foreign()"), () -> "out:\n" + out);
        assertTrue(w.isEmpty(), () -> "warnings: " + w);
    }

    @Test
    void nestedVersionDirectiveCommented() {
        Map<String, String> f = new HashMap<>();
        f.put("minecraft:shaders/include/v.glsl", "#version 150\nfloat v() { return 1.0; }\n");
        String out = inline(f, "#version 150\n#moj_import <v.glsl>\n", "shaders/core/",
                new ArrayList<>());
        assertTrue(out.contains("/*#version 150*/"), () -> "out:\n" + out);
        // 顶层 #version 不受内联影响（transform 负责升级）
        assertTrue(out.startsWith("#version 150\n"), () -> "out:\n" + out);
    }
}
