package com.pixelonmetal.compat;

import com.pixelonmetal.backend.PomBudget;
import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.facade.PomDrawEngine;
import com.pixelonmetal.facade.PomStats;

import java.util.HashMap;
import java.util.Map;

/**
 * P2/m2 Embeddium 替身基建：GL int 句柄空间 ↔ native long 句柄注册表。
 *
 * 模型：GlObject.setHandle(int) 只允许 int —— Embeddium 侧对象携带的是我们
 * 分配的伪 GL id（自增计数器），真实 MTL 资源句柄经本注册表间接映射。
 * 资源本体物化/释放全走 PomBridge；桥未 READY 时操作计数跳过（不 crash），
 * 与 facade 层「拒绝语义」一致。
 */
public final class PomGl {
    private PomGl() {}

    // I-5：compat id 也抬到独立高位段，避免与 facade/真 GL 低位 id
    // 在任何共享表/日志/交叉路径上混淆（compat 表自体不受影响）。
    private static int nextId = 0x50000000;   // 0 保留=GL null 对象语义
    private static final Map<Integer, Long> HANDLES = new HashMap<>();  // glId → native handle
    private static final Map<Integer, Long> SIZES = new HashMap<>();    // buf glId → byte size

    public static int allocId() { return nextId++; }

    public static boolean ready() { return PomBridge.state() == PomBridge.State.READY; }

    /** 物化 native buffer（幂等：已物化且容量足够则复用；不足则替换重建）。 */
    public static long bufferHandle(int glId, long size) {
        Long h = HANDLES.get(glId);
        Long cap = SIZES.get(glId);
        if (h != null && h != 0 && cap != null && cap >= size) return h;
        if (h != null && h != 0) PomDrawEngine.deferRelease(h); // 扩容：旧柄延迟释放（I-10：pending 可能还挂着它）
        long nh = PomBudget.allow(Math.max(1, size)) ? PomBridge.pomBufCreate(PomBridge.device(), Math.max(1, size), 0) : 0;
        if (nh == 0) { PomStats.hit("compat.allocFail"); HANDLES.remove(glId); return 0; }
        PomStats.add("bufAlloc.compat", Math.max(1, size));
        HANDLES.put(glId, nh);
        SIZES.put(glId, size);
        return nh;
    }

    public static long lookup(int glId) { return HANDLES.getOrDefault(glId, 0L); }
    public static long size(int glId) { return SIZES.getOrDefault(glId, 0L); }

    /** 归因探针：本表在册 buffer 名义字节和（Metal 堆分解用）。 */
    public static long totalBytes() {
        long s = 0; for (Long v : SIZES.values()) s += v; return s;
    }

    public static void release(int glId) {
        Long h = HANDLES.remove(glId);
        SIZES.remove(glId);
        if (h != null && h != 0) PomDrawEngine.deferRelease(h); // I-10：delete 后 pending 上传/copy 仍引用此柄
    }

    /** 登记外部物化句柄（如 CommandList 创建路径外的场景）。 */
    public static void register(int glId, long nativeHandle, long size) {
        HANDLES.put(glId, nativeHandle);
        SIZES.put(glId, size);
    }

    // ---- m2a shader/program 元数据（m3 PomChunkProgram 消费的语义载体）----

    private static int nextUniformIdx = 1;
    private static final Map<String, Integer> UNIFORM_IDX = new HashMap<>();   // prog:name → loc
    private static final Map<Long, Integer> UBO_BINDING = new HashMap<>();     // (prog,index)→binding
    private static final Map<Long, Integer> ATTRIB_BINDING = new HashMap<>();  // (prog,name)→loc

    /** glGetUniformLocation 等价物：同一 program 内同名 uniform 稳定同值。 */
    public static int uniformIndex(int program, String name) {
        return UNIFORM_IDX.computeIfAbsent(program + ":" + name, k -> nextUniformIdx++);
    }

    /** glUniformBlockBinding 等价物：记录 program+blockIndex→bindingPoint。 */
    public static void uboBinding(int program, int blockIndex, int bindingPoint) {
        UBO_BINDING.put(((long) program << 32) | (blockIndex & 0xffffffffL), bindingPoint);
        PomStats.hit("compat.uboBind");
    }

    public static int uboBindingPoint(int program, int blockIndex) {
        return UBO_BINDING.getOrDefault(((long) program << 32) | (blockIndex & 0xffffffffL), -1);
    }

    /** glBindAttribLocation 等价物：记录 program 的 name→loc 固定绑点。 */
    public static void attribBinding(int program, String name, int loc) {
        ATTRIB_BINDING.put(((long) program << 32) | name.hashCode(), loc);
        PomStats.hit("compat.attribBind");
    }

    // ---- m3：program 绑定态 + uniform 值影子（PomChunkProgram.packUbo 消费）----

    private static int boundProgram = 0;
    /** loc → 值（Float / Integer / float[]（3/4/16 元））。 */
    private static final Map<Integer, Object> UNIFORM_VAL = new HashMap<>();

    public static void bindProgram(int program) { boundProgram = program; }
    public static int boundProgram() { return boundProgram; }

    /** 已登记 loc 反查（未登记返 -1——区分「从未绑名」与 loc=0）。 */
    public static int uniformLocOf(int program, String name) {
        return UNIFORM_IDX.getOrDefault(program + ":" + name, -1);
    }

    public static Object uniformVal(int loc) { return UNIFORM_VAL.get(loc); }

    /** L2v2②：uniform 写代际——chunk UBO 下发的影子键
     * （PomDrawEngine.sentUboGen 同值即跳过 flushUbo 整段）。 */
    private static long UNIFORM_GEN = 0;
    public static long uniformGen() { return UNIFORM_GEN; }

    public static void setUniInt(int loc, int v) { UNIFORM_VAL.put(loc, v); UNIFORM_GEN++; }
    public static void setUniFloat(int loc, float v) { UNIFORM_VAL.put(loc, v); UNIFORM_GEN++; }

    /** vec3/vec4/mat4 统一 float[] 存储；同 loc 复用数组减少分配。 */
    public static void setUniV(int loc, float[] v) {
        Object o = UNIFORM_VAL.get(loc);
        float[] a = (o instanceof float[] f && f.length == v.length) ? f : v.clone();
        if (a != v) System.arraycopy(v, 0, a, 0, Math.min(a.length, v.length));
        UNIFORM_VAL.put(loc, a);
        UNIFORM_GEN++;
    }

    public static void setUni3(int loc, float x, float y, float z) {
        Object o = UNIFORM_VAL.get(loc);
        float[] a = (o instanceof float[] f && f.length >= 3) ? f : new float[3];
        a[0] = x; a[1] = y; a[2] = z;
        UNIFORM_VAL.put(loc, a);
        UNIFORM_GEN++;
    }

    /** mat4 → 16 元 float[]（joml get 为列主序，与 MSL float4x4 同构）。 */
    public static void setUniMat4(int loc, org.joml.Matrix4fc m) {
        Object o = UNIFORM_VAL.get(loc);
        float[] a = (o instanceof float[] f && f.length == 16) ? f : new float[16];
        m.get(a);
        UNIFORM_VAL.put(loc, a);
        UNIFORM_GEN++;
    }

    /** program 删除时顺带清值影子（loc 一并从 UNIFORM_VAL 摘除，防影子膨胀）。 */
    public static void releaseProgramUniforms(int program) {
        String prefix = program + ":";
        UNIFORM_IDX.entrySet().removeIf(e -> {
            if (!e.getKey().startsWith(prefix)) return false;
            UNIFORM_VAL.remove(e.getValue());
            return true;
        });
        UBO_BINDING.keySet().removeIf(k -> (int) (k >> 32) == program);
        if (boundProgram == program) boundProgram = 0;
        UNIFORM_GEN++;   // 值影子摘除同样改 UBO 结果 → 代际++
    }
}
