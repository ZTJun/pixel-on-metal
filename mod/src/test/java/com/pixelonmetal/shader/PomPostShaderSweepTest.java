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
 * vanilla post-processing shader 全量 sweep（P1d）：与 core sweep 同门控
 * -Dpom.test.shaders=<assets/minecraft/shaders 目录>；枚举 shaders/program/*.json，
 * 取 vertex/fragment 名读同目录 .vsh/.fsh，走与 core 相同的 transform→全链编译。
 * 差异点：post JSON 的 samplers[] 可含 "file":true 型 aux sampler（PNG 路径不是
 * shader，跳过不占 unit）；attributes 恒 ["Position"]；无 UBO block 语义差异——
 * 散置 uniform 由 transform collectExtras 兜底并入块，与 core 同规则。
 */
class PomPostShaderSweepTest {

    private static final Path DIR = dir();
    private static final Pattern RE_IMPORT =
            Pattern.compile("#\\h*moj_import\\h*(?:\"([^\"]+)\"|<([^>]+)>)");

    private static Path dir() {
        String d = System.getProperty("pom.test.shaders", "");
        return d.isEmpty() ? null : Path.of(d);
    }

    @Test
    void allVanillaPostShadersCompile() throws IOException {
        Assumptions.assumeTrue(DIR != null && Files.isDirectory(DIR.resolve("program")),
                () -> "-Dpom.test.shaders=<shaders dir> 未提供，跳过 post 全量 sweep");
        Path program = DIR.resolve("program");
        Map<String, List<String>> failures = new TreeMap<>();
        Map<String, List<String>> warnMap = new TreeMap<>();
        int count = 0;

        try (DirectoryStream<Path> ds = Files.newDirectoryStream(program, "*.json")) {
            for (Path jsonPath : ds) {
                String programName = jsonPath.getFileName().toString().replace(".json", "");
                JsonObject json = JsonParser.parseString(Files.readString(jsonPath)).getAsJsonObject();

                List<PomUboLayout.Spec> specs = new ArrayList<>();
                JsonArray uniforms = json.getAsJsonArray("uniforms");
                if (uniforms != null) {
                    for (JsonElement el : uniforms) {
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
                        // "file":true → PNG aux 纹理，不是 shader 资源，不占编译 sampler unit
                        if (s.has("file") && s.get("file").getAsBoolean()) continue;
                        samplers.add(s.get("name").getAsString());
                    }
                }
                List<String> attribs = new ArrayList<>();
                JsonArray attrJson = json.getAsJsonArray("attributes");
                if (attrJson != null) {
                    for (JsonElement el : attrJson) attribs.add(el.getAsString());
                }

                String vsh = readGlsl(program.resolve(json.get("vertex").getAsString() + ".vsh"));
                String fsh = readGlsl(program.resolve(json.get("fragment").getAsString() + ".fsh"));
                if (vsh == null || fsh == null) {
                    failures.computeIfAbsent(programName, k -> new ArrayList<>()).add("missing source");
                    System.out.println("[pom-post-sweep] FAIL " + programName + " (missing source)");
                    continue;
                }

                List<String> warnings = new ArrayList<>();
                PomGlslTransform.Out out = PomGlslTransform.transform(vsh, fsh,
                        new PomGlslTransform.Spec(specs, samplers, attribs), warnings);
                if (!warnings.isEmpty()) warnMap.put(programName, warnings);

                PomShaderChain.Stage vs = PomShaderChain.compile(out.vsh(), true,
                        programName + ".vsh", out.vBinds());
                PomShaderChain.Stage fs = PomShaderChain.compile(out.fsh(), false,
                        programName + ".fsh", out.fBinds());
                List<String> errs = new ArrayList<>();
                if (vs == null) errs.add("vsh chain");
                if (fs == null) errs.add("fsh chain");
                if (vs != null && !vs.msl.contains("main0")) errs.add("vsh no main0");
                if (fs != null && !fs.msl.contains("main0")) errs.add("fsh no main0");
                PomShaderChain.release(vs);
                PomShaderChain.release(fs);
                if (!errs.isEmpty()) {
                    failures.put(programName, errs);
                    System.out.println("[pom-post-sweep] FAIL " + programName + " " + errs);
                } else {
                    System.out.println("[pom-post-sweep] PASS " + programName);
                }
                count++;
            }
        }

        if (!warnMap.isEmpty()) {
            System.out.println("[pom-post-sweep] warnings: " + warnMap);
        }
        assertTrue(count > 0, "no program JSON found under " + program);
        assertTrue(failures.isEmpty(),
                "post shader chain failures (" + failures.size() + "): " + failures);
        System.out.println("[pom-post-sweep] " + count + " post programs compiled OK");
    }

    /** moj_import 自内联（与 core sweep/PomPrograms 同 vanilla/Forge 语义；
     *  program 源实测无 import，保留兜底）。 */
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
            String combined = prefix + name;
            Path target = quoted
                    ? topDir.resolve(combined).normalize()
                    : DIR.resolve("include").resolve(combined).normalize();
            if (!seen.add(target.toString()) || !Files.isRegularFile(target)) continue;
            String inc = Files.readString(target)
                    .replaceAll("(?m)^\\h*#\\h*version\\h*\\d+[^\\v]*", "/*$0*/");
            out.append(inline(inc, topDir, quoted ? dirOf(combined) : "", seen));
        }
        return out.toString();
    }

    private static String dirOf(String p) {
        int i = p.lastIndexOf('/');
        return i < 0 ? "" : p.substring(0, i + 1);
    }
}
