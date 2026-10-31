package com.pixelonmetal.shader;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * std140 UBO 布局表（uniform-strategies §3.1 单源双产物）：
 * 输入 (JSON name/type/count) 或 GLSL 额外声明，输出 ①布局 offset 表 ②块声明文本。
 * 布局规则：标量 4B、vec2 8B、vec3/4 16B 对齐；matN = N 列 vecN、列距 16B；
 * 数组元素 stride 一律抬到 16B；块总长 16B 对齐（IViewRotMat 是 mat3，三段列拷命中）。
 */
public final class PomUboLayout {

    /** 一条字段：off=块内字节偏移；写入形参 (arrLen,elemStride,cols,colFloats,intKind)。 */
    public static final class Field {
        public final String name;
        public final String glslType;   // int/float/vec4/mat3/bool…（数组时=元素类型）
        public final int arrayLen;      // ≥1；>1 表示 name[arrayLen]
        public final int offset;
        public final int size;          // 含数组/矩阵 padding 的占位字节
        public final int elemStride;    // 数组元素字节距（非数组=0）
        public final int cols;          // 矩阵列数（标量/vec=1）
        public final int colFloats;     // 每列分量数（标量/vec=vec 维数）
        public final boolean intKind;   // true=读 IntBuffer，false=读 FloatBuffer

        Field(String name, String glslType, int arrayLen, int offset, int size,
              int elemStride, int cols, int colFloats, boolean intKind) {
            this.name = name; this.glslType = glslType; this.arrayLen = arrayLen;
            this.offset = offset; this.size = size; this.elemStride = elemStride;
            this.cols = cols; this.colFloats = colFloats; this.intKind = intKind;
        }

        /** 块内声明文本："mat4 ModelViewMat;" / "float Foo[3];" */
        String decl() {
            return arrayLen > 1 ? glslType + " " + name + "[" + arrayLen + "];"
                                : glslType + " " + name + ";";
        }
    }

    private final List<Field> fields;
    private final Map<String, Field> byName;
    private final int size;

    private PomUboLayout(List<Field> fields, int size) {
        this.fields = fields;
        this.size = size;
        this.byName = new HashMap<>();
        for (Field f : fields) byName.put(f.name, f);
    }

    /** @return null 若无字段（不产块）。 */
    public static PomUboLayout build(List<Spec> specs) {
        if (specs.isEmpty()) return null;
        List<Field> fields = new ArrayList<>(specs.size());
        int off = 0;
        for (Spec s : specs) {
            Geom g = geomOf(s.glslType);
            if (g == null) continue; // 未知类型：调用方已告警
            int baseAlign = s.arrayLen > 1 ? 16 : g.align;
            int elemSize = s.arrayLen > 1 ? round16(g.size) : g.size;
            int fieldSize = s.arrayLen > 1 ? elemSize * s.arrayLen : g.size;
            off = align(off, baseAlign);
            fields.add(new Field(s.name, s.glslType, s.arrayLen, off, fieldSize,
                    s.arrayLen > 1 ? elemSize : 0, g.cols, g.colFloats, s.intKind));
            off += fieldSize;
        }
        if (fields.isEmpty()) return null;
        return new PomUboLayout(fields, round16(off));
    }

    /** JSON (name,type,count) → 规格；GLSL 额外声明同样入此口。 */
    public static final class Spec {
        public final String name;
        public final String glslType;
        public final int arrayLen;
        final boolean intKind;

        private Spec(String name, String glslType, int arrayLen, boolean intKind) {
            this.name = name; this.glslType = glslType; this.arrayLen = arrayLen;
            this.intKind = intKind;
        }

        /** JSON uniforms[] 项 → 规格（type ∈ int|float|matrixNxN）。 */
        public static Spec fromJson(String name, String jsonType, int count) {
            switch (jsonType) {
                case "int" -> {
                    return scalar(name, "int", "ivec", count, true);
                }
                case "float" -> {
                    return scalar(name, "float", "vec", count, false);
                }
                case "matrix2x2" -> {
                    return matrix(name, "mat2", 4, count);
                }
                case "matrix3x3" -> {
                    return matrix(name, "mat3", 9, count);
                }
                case "matrix4x4" -> {
                    return matrix(name, "mat4", 16, count);
                }
                default -> {
                    return null; // double 等未知类型
                }
            }
        }

        /** GLSL 源扫描到的散置声明（JSON 之外的兜底字段，仅占布局、无值源）。 */
        public static Spec fromGlsl(String name, String glslType, int arrayLen) {
            return new Spec(name, glslType, Math.max(1, arrayLen), glslType.startsWith("i")
                    || glslType.startsWith("u") || glslType.equals("bool") || glslType.startsWith("bvec"));
        }

        private static Spec scalar(String name, String one, String vec, int count, boolean intKind) {
            if (count >= 2 && count <= 4) return new Spec(name, vec + count, 1, intKind);
            return new Spec(name, one, Math.max(1, count), intKind); // count=1 标量；>4 → name[count]
        }

        private static Spec matrix(String name, String mat, int elemsPer, int count) {
            if (count == elemsPer) return new Spec(name, mat, 1, false);
            if (count > elemsPer && count % elemsPer == 0) return new Spec(name, mat, count / elemsPer, false);
            return new Spec(name, "float", Math.max(1, count), false); // 畸形 count → float 数组兜底
        }
    }

    private record Geom(int align, int size, int cols, int colFloats) {}

    private static Geom geomOf(String t) {
        return switch (t) {
            case "float", "int", "bool", "uint" -> new Geom(4, 4, 1, 1);
            case "vec2", "ivec2", "bvec2", "uvec2" -> new Geom(8, 8, 1, 2);
            // vec3：对齐 16 但 size 12——std140 允许下一成员挤进尾部 4B（{vec3;float;}
            // glslang 实测 float@12，SPIRV-Cross 生成 packed_float3）。数组 stride
            // 仍 round16(12)=16 不变。B-1 修复：原 size16 会让后续成员偏移整体 +4。
            case "vec3", "ivec3", "bvec3", "uvec3" -> new Geom(16, 12, 1, 3);
            case "vec4", "ivec4", "bvec4", "uvec4" -> new Geom(16, 16, 1, 4);
            case "mat2", "mat2x2" -> new Geom(16, 32, 2, 2);
            case "mat2x3" -> new Geom(16, 32, 2, 3); // matCxR：C 列 R 行
            case "mat3x2" -> new Geom(16, 48, 3, 2);
            case "mat2x4" -> new Geom(16, 32, 2, 4);
            case "mat4x2" -> new Geom(16, 64, 4, 2);
            case "mat3", "mat3x3" -> new Geom(16, 48, 3, 3);
            case "mat3x4" -> new Geom(16, 48, 3, 4);
            case "mat4x3" -> new Geom(16, 64, 4, 3);
            case "mat4", "mat4x4" -> new Geom(16, 64, 4, 4);
            default -> null;
        };
    }

    private static int align(int v, int a) { return (v + a - 1) / a * a; }
    private static int round16(int v) { return align(v, 16); }

    public List<Field> fields() { return fields; }
    public Field field(String name) { return byName.get(name); }
    /** 块总长（16B 对齐，含尾 pad）。 */
    public int size() { return size; }

    /** 匿名块声明：成员自动注入作用域，shader 引用零改写（VulkanMod-1.20.x 同法）。 */
    public String blockDecl() {
        StringBuilder sb = new StringBuilder(64 + fields.size() * 32);
        sb.append("layout(std140, binding = 0) uniform PomUniforms {\n");
        for (Field f : fields) sb.append("    ").append(f.decl()).append('\n');
        return sb.append("};\n").toString();
    }
}
