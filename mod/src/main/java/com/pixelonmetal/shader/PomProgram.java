package com.pixelonmetal.shader;

import com.pixelonmetal.facade.PomStats;
import java.util.Map;

/**
 * 一个 ShaderInstance 的 Metal 侧物化记录：
 * GL 假 program id → {v/f Stage（MSL+lib/fn 懒物化）、std140 布局、sampler 单元表、vsh 属性 location 表、UBO 影子}。
 * Stage 由 PomShaderChain 按变换后 GLSL 全文缓存——同名共享源跨实例去重；
 * shadow/布局每实例一份（Uniform 值源归实例所有）。
 */
public final class PomProgram {
    private final String name;
    private final int glProgramId;
    private final PomShaderChain.Stage vertex;
    private final PomShaderChain.Stage fragment;
    private final PomUboLayout layout;
    private final Map<String, Integer> samplerUnit;
    private final Map<String, Integer> attribLoc;
    private final PomUboShadow shadow;

    PomProgram(String name, int glProgramId,
               PomShaderChain.Stage vertex, PomShaderChain.Stage fragment,
               PomUboLayout layout, Map<String, Integer> samplerUnit,
               Map<String, Integer> attribLoc, PomUboShadow shadow) {
        this.name = name;
        this.glProgramId = glProgramId;
        this.vertex = vertex;
        this.fragment = fragment;
        this.layout = layout;
        this.samplerUnit = samplerUnit;
        this.attribLoc = attribLoc;
        this.shadow = shadow;
    }

    public String name() { return name; }
    public int glProgramId() { return glProgramId; }
    public PomUboLayout layout() { return layout; }
    public Map<String, Integer> samplerUnit() { return samplerUnit; }
    public Map<String, Integer> attribLoc() { return attribLoc; }
    public PomUboShadow shadow() { return shadow; }

    /** vertex MTLFunction 句柄；桥未 READY 返 0，失败返 -1（PomShaderChain.Stage 语义）。 */
    public long vertexFunction() { return vertex.function(); }
    public long fragmentFunction() { return fragment.function(); }

    // ---- I-17 logicOp 变体：op → [lib, fn] 懒物化（framebuffer fetch MSL，
    //  仅 gui_text_highlight 类 OR_REVERSE 用户实际触发；lib/fn 生命周期
    //  跟 Stage 同款——进程级缓存不逐帧释放）。 ----
    private final Map<Integer, long[]> logicFns = new java.util.HashMap<>();
    private boolean logicDead;

    /** GL 逻辑操作码变体 fragment fn；变体不可生成/编译失败返 -1（调用方回退基础 ffn）。 */
    public synchronized long fragmentFunctionLogic(int op) {
        long[] r = logicFns.get(op);
        if (r != null) return r[1];
        if (logicDead || com.pixelonmetal.bridge.PomBridge.state()
                != com.pixelonmetal.bridge.PomBridge.State.READY) return -1;
        String v = PomLogicOp.variantMsl(fragment.msl, op);
        // P2d-A4：手术失败静默熔断会让逻辑 op 无声消失——打点可诊断
        // （SPVC 输出签名漂移是头号嫌疑；markKV 一次性留指纹）。
        if (v == null) {
            logicDead = true;
            PomStats.hit("logicOp.noVar");
            com.pixelonmetal.diag.PomState.markKV("LOGICOP_VAR_NULL",
                    "op=" + op + " prog=" + name);
            return -1;
        }
        long lib = com.pixelonmetal.bridge.PomBridge.pomLibCreate(
                com.pixelonmetal.bridge.PomBridge.device(), v);
        if (lib == 0) {
            com.pixelonmetal.diag.PomState.markKV("LOGICOP_LIB_FAIL",
                    com.pixelonmetal.bridge.PomBridge.pomLastErrorMessage());
            // R7：MSL 编译失败是确定性的——按 op 记失败哨兵，不再每 draw 重试
            logicFns.put(op, new long[]{0, -1});
            return -1;
        }
        long fn = com.pixelonmetal.bridge.PomBridge.pomFnCreate(lib, "main0");
        if (fn == 0) {
            com.pixelonmetal.diag.PomState.markKV("LOGICOP_FN_FAIL",
                    com.pixelonmetal.bridge.PomBridge.pomLastErrorMessage());
            com.pixelonmetal.bridge.PomBridge.pomRelease(lib);
            logicFns.put(op, new long[]{0, -1});
            return -1;
        }
        logicFns.put(op, new long[]{lib, fn});
        return fn;
    }

    /** sampler 的 GL 侧 location 编码：unit 直接返回（apply 中被 glUniform1i 吞，无实际用途）。 */
    public Integer samplerLocation(String name) { return samplerUnit.get(name); }

    /** uniform 的 location 编码：返回 std140 offset（非负即可——装箱按 name 查 layout）。 */
    public int uniformLocation(String name) {
        PomUboLayout.Field f = layout != null ? layout.field(name) : null;
        return f != null ? f.offset : -1;
    }

    /** 释放：Stage 引用计数 -1（共享源可能仍被其他实例持有）；shadow 释放；
     *  logicOp 变体 lib/fn 全放（MTLRenderPipelineState 已烘焙代码，不持有 fn）。 */
    public synchronized void release() {
        PomShaderChain.release(vertex);
        PomShaderChain.release(fragment);
        if (shadow != null) shadow.release();
        for (long[] lf : logicFns.values()) {
            if (lf[1] > 0) com.pixelonmetal.bridge.PomBridge.pomRelease(lf[1]);
            if (lf[0] > 0) com.pixelonmetal.bridge.PomBridge.pomRelease(lf[0]);
        }
        logicFns.clear();
    }
}
