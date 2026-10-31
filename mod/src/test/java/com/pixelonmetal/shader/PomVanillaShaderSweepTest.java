package com.pixelonmetal.shader;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * vanilla core shader 全量 sweep：-Dpom.test.shaders=<assets/minecraft/shaders 目录>
 * 指向外部游戏资源时启用；对每对 <name>.vsh/.fsh 做 moj_import 内联 + 全链编译。
 * 不依赖 MC 运行时——JSON 解析用 gson（mod classpath 已有），文件直读文件系统。
 * 报告失败 shader 名单与告警，逐文件断言以便定位。
 */
class PomVanillaShaderSweepTest {

    private static final Path DIR = dir();
    private static final Pattern RE_IMPORT =
            Pattern.compile("#\\h*moj_import\\h*(?:\"([^\"]+)\"|<([^>]+)>)");

    private static Path dir() {
        String d = System.getProperty("pom.test.shaders", "");
        return d.isEmpty() ? null : Path.of(d);
    }

    @Test
    void allVanillaCoreShadersCompile() throws IOException {
        Assumptions.assumeTrue(DIR != null && Files.isDirectory(DIR.resolve("core")),
                () -> "-Dpom.test.shaders=<shaders dir> 未提供，跳过全量 sweep");
        Path core = DIR.resolve("core");
        Map<String, List<String>> failures = new TreeMap<>();
        Map<String, List<String>> warnMap = new TreeMap<>();
        int count = 0;

        try (DirectoryStream<Path> ds = Files.newDirectoryStream(core, "*.json")) {
            for (Path jsonPath : ds) {
                String shaderName = jsonPath.getFileName().toString().replace(".json", "");
                JsonObject json = JsonParser.parseString(Files.readString(jsonPath)).getAsJsonObject();

                List<PomUboLayout.Spec> specs = new ArrayList<>();
                JsonArray uniforms = json.getAsJsonArray("uniforms");
                if (uniforms != null) {
                    for (JsonElement el : uniforms) {
                        // GsonHelper.getAsJsonObject(el,"uniform") 语义：无 key → 元素自身（vanilla 平铺形态）
                        JsonObject o = el.getAsJsonObject();
                        JsonObject u = o.has("uniform") ? o.getAsJsonObject("uniform") : o;
                        PomUboLayout.Spec s = PomUboLayout.Spec.fromJson(
                                u.get("name").getAsString(), u.get("type").getAsString(),
                                u.get("count").getAsInt());
                        if (s != null) specs.add(s);
                    }
                }
                List<String> samplers = new ArrayList<>();
                JsonArray samplersJson = json.getAsJsonArray("samplers");
                if (samplersJson != null) {
                    for (JsonElement el : samplersJson) {
                        JsonObject o = el.getAsJsonObject();
                        JsonObject s = o.has("sampler") ? o.getAsJsonObject("sampler") : o;
                        samplers.add(s.get("name").getAsString());
                    }
                }
                // attributes 用 VertexFormat 元素序——JSON attributes[] 顺序与之等价（vanilla 校验用）
                List<String> attribs = new ArrayList<>();
                JsonArray attrJson = json.getAsJsonArray("attributes");
                if (attrJson != null) {
                    for (JsonElement el : attrJson) attribs.add(el.getAsString());
                }

                String vsh = readGlsl(core.resolve(json.get("vertex").getAsString() + ".vsh"));
                String fsh = readGlsl(core.resolve(json.get("fragment").getAsString() + ".fsh"));
                if (vsh == null || fsh == null) {
                    failures.computeIfAbsent(shaderName, k -> new ArrayList<>()).add("missing source");
                    continue;
                }

                List<String> warnings = new ArrayList<>();
                PomGlslTransform.Out out = PomGlslTransform.transform(vsh, fsh,
                        new PomGlslTransform.Spec(specs, samplers, attribs), warnings);
                if (!warnings.isEmpty()) warnMap.put(shaderName, warnings);

                PomShaderChain.Stage vs = PomShaderChain.compile(out.vsh(), true,
                        shaderName + ".vsh", out.vBinds());
                PomShaderChain.Stage fs = PomShaderChain.compile(out.fsh(), false,
                        shaderName + ".fsh", out.fBinds());
                if (vs == null) failures.computeIfAbsent(shaderName, k -> new ArrayList<>()).add("vsh chain");
                if (fs == null) failures.computeIfAbsent(shaderName, k -> new ArrayList<>()).add("fsh chain");
                if (vs != null && !vs.msl.contains("main0"))
                    failures.computeIfAbsent(shaderName, k -> new ArrayList<>()).add("vsh no main0");
                if (fs != null && !fs.msl.contains("main0"))
                    failures.computeIfAbsent(shaderName, k -> new ArrayList<>()).add("fsh no main0");
                PomShaderChain.release(vs);
                PomShaderChain.release(fs);
                count++;
            }
        }

        if (!warnMap.isEmpty()) {
            System.out.println("[pom-sweep] warnings: " + warnMap);
        }
        assertTrue(count > 0, "no shader JSON found under " + core);
        assertTrue(failures.isEmpty(),
                "shader chain failures (" + failures.size() + "): " + failures);
        System.out.println("[pom-sweep] " + count + " shader pairs compiled OK");
    }

    /** moj_import 自内联（sweep 版，与 PomPrograms.inlineImports 同 vanilla/Forge 语义：
     *  quoted ""→s1Dir(顶层源目录)+递归前缀链累积，angle <>→shaders/include/+前缀链；
     *  quoted 链前缀=未解析合并名目录段，angle 层重置 ""。ns 恒 minecraft）。 */
    private static String readGlsl(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return null;
        Path parent = file.getParent();
        return inline(Files.readString(file),
                parent == null ? Path.of("") : parent, "", new HashSet<>());
    }

    private static String inline(String src, Path topDir, String prefix,
                                 Set<String> seen) throws IOException {
        String[] lines = src.split("\n", -1);
        StringBuilder out = new StringBuilder(src.length() * 2);
        for (String line : lines) {
            Matcher m = RE_IMPORT.matcher(line);
            if (!m.find()) {
                out.append(line).append('\n');
                continue;
            }
            boolean quoted = m.group(1) != null;
            String name = quoted ? m.group(1) : m.group(2);
            String combined = prefix + name;   // ehq $$11：quoted/angle 同加前缀
            Path target = quoted
                    ? topDir.resolve(combined).normalize()
                    : DIR.resolve("include").resolve(combined).normalize();
            if (!seen.add(target.toString()) || !Files.isRegularFile(target)) continue;
            // 同 PomPrograms：内嵌 chunk 的 #version 注释化
            String inc = Files.readString(target)
                    .replaceAll("(?m)^\\h*#\\h*version\\h*\\d+[^\\v]*", "/*$0*/");
            // quoted 链前缀=合并名目录段；angle 重置回 topDir 根
            out.append(inline(inc, topDir, quoted ? dirOf(combined) : "", seen));
        }
        return out.toString();
    }

    private static String dirOf(String p) {
        int i = p.lastIndexOf('/');
        return i < 0 ? "" : p.substring(0, i + 1);
    }
}
