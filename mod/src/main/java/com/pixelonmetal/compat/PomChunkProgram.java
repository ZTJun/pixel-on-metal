package com.pixelonmetal.compat;

import com.pixelonmetal.backend.PomBudget;
import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.facade.PomStats;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * P2/m3：Embeddium chunk program 替身——手写 MSL 语义等价物（GLSL 翻译链不走，
 * 因为 chunk shader 的 GLSL 330 uvec/采样语义超出 PomGlslTransform 的 vanilla
 * 支持面；语义按 vendor/embeddium block_layer_opaque.{vsh,fsh} 逐行对齐）。
 *
 * program 检测：bindUniform("u_RegionOffset") 被登记即视为 chunk program
 * （opaque/cutout/translucent 同模板；fog 变体按 uniform 登记与否兜底）。
 *
 * UBO（自定 ABI，[[buffer(1)]]，176B）：
 *   0   float4x4 proj        u_ProjectionMatrix
 *   64  float4x4 mv          u_ModelViewMatrix
 *   128 float4 regionShape   xyz=u_RegionOffset, w=u_FogShape(as float,-1=未登记)
 *   144 float4 fogColor      u_FogColor
 *   160 float4 fogParams     x=u_FogStart y=u_FogEnd z=fogEnabled w=0
 *
 * 顶点格式两入口（stride 识别，同一 UBO）：
 *   COMPACT 20B ：attr0 ushort4@0 posId / attr1 uchar4N@8 color /
 *                 attr2 ushort2@12 texUv / attr3 ushort2@16 lightUv
 *   VANILLA 28B ：attr0 float3@0 pos    / attr1 uchar4N@12 color /
 *                 attr2 float2@16 texUv / attr3 uint@24 packedLight
 */
public final class PomChunkProgram {
    public static final int UBO_INDEX = 1;
    private static final int UBO_LEN = 176;

    public static final int FMT_COMPACT = 0;
    public static final int FMT_VANILLA = 1;
    public static final int FMT_UNKNOWN = -1;

    private static final Map<Integer, PomChunkProgram> PROGRAMS = new HashMap<>();
    private static final ByteBuffer UBO = MemoryUtil.memAlloc(UBO_LEN);

    /** chunk program 判定：登记过 u_RegionOffset 绑点。 */
    public static boolean isChunkProgram(int prog) {
        return prog != 0 && PomGl.uniformLocOf(prog, "u_RegionOffset") >= 0;
    }

    public static PomChunkProgram of(int prog) {
        return PROGRAMS.computeIfAbsent(prog, PomChunkProgram::new);
    }

    /** tessellation 属性表 → 格式判定（未知返 FMT_UNKNOWN，调用方 skip）。 */
    public static int formatOf(int stride, int attr0Fmt, int attr3Fmt, int attr3Count) {
        if (stride == 20) return FMT_COMPACT;
        if (stride == 28) return FMT_VANILLA;
        return FMT_UNKNOWN;
    }

    private final int prog;
    private long vfnC, ffn, vfnV;
    private boolean failed;
    private boolean locsReady;
    private int lProj = -1, lMv = -1, lRegion = -1;
    private int lFogShape = -1, lFogColor = -1, lFogStart = -1, lFogEnd = -1;

    private PomChunkProgram(int prog) { this.prog = prog; }

    public long vfn(int fmt) { ensure(); return fmt == FMT_VANILLA ? vfnV : vfnC; }
    public long ffn() { ensure(); return ffn; }
    public boolean failed() { ensure(); return failed; }

    private void ensure() {
        if (failed || (vfnC != 0 && ffn != 0 && vfnV != 0)) return;
        if (!PomGl.ready()) return;
        long t0 = com.pixelonmetal.facade.PomStall.begin();
        long lib = PomBridge.pomLibCreate(PomBridge.device(), MSL);
        com.pixelonmetal.facade.PomStall.end(t0, "lib.chunk");
        if (lib == 0) { failed = true; PomStats.hit("chunk.libFail"); return; }
        vfnC = PomBridge.pomFnCreate(lib, "pomChunkVS_compact");
        vfnV = PomBridge.pomFnCreate(lib, "pomChunkVS_vanilla");
        ffn  = PomBridge.pomFnCreate(lib, "pomChunkFS");
        if (vfnC == 0 || vfnV == 0 || ffn == 0) { failed = true; PomStats.hit("chunk.fnFail"); }
        // lib 句柄不释放——vfn/ffn 持有其函数引用（retained 体系随进程存活，§E1）
        resolveLocs();
    }

    private void resolveLocs() {
        if (locsReady) return;
        lProj     = PomGl.uniformLocOf(prog, "u_ProjectionMatrix");
        lMv       = PomGl.uniformLocOf(prog, "u_ModelViewMatrix");
        lRegion   = PomGl.uniformLocOf(prog, "u_RegionOffset");
        lFogShape = PomGl.uniformLocOf(prog, "u_FogShape");
        lFogColor = PomGl.uniformLocOf(prog, "u_FogColor");
        lFogStart = PomGl.uniformLocOf(prog, "u_FogStart");
        lFogEnd   = PomGl.uniformLocOf(prog, "u_FogEnd");
        locsReady = true;
    }

    /**
     * 影子 uniform → UBO 打包 + enc 双侧下发（v/f 同 buffer(1)）。
     * 未登记 loc=-1 取默认值；雾未登记 uniform → fogEnabled=0（NONE 变体）。
     */
    public void flushUbo(long enc) {
        resolveLocs();
        putMat(0, lProj);
        putMat(64, lMv);
        float[] region = vec3(lRegion);
        UBO.putFloat(128, region[0]).putFloat(132, region[1]).putFloat(136, region[2]);
        Object sh = PomGl.uniformVal(lFogShape);
        UBO.putFloat(140, sh instanceof Integer i ? i : 0);
        float[] fc = vec4(lFogColor, 0f);
        UBO.putFloat(144, fc[0]).putFloat(148, fc[1]).putFloat(152, fc[2]).putFloat(156, fc[3]);
        float fs = scalar(lFogStart, 0), fe = scalar(lFogEnd, 0);
        boolean fogOn = lFogStart >= 0 && lFogEnd >= 0;
        UBO.putFloat(160, fs).putFloat(164, fe).putFloat(168, fogOn ? 1f : 0f).putFloat(172, 0);
        long addr = MemoryUtil.memAddress(UBO);
        PomBridge.pomRpeSetVertexBytes(enc, UBO_INDEX, addr, UBO_LEN);
        PomBridge.pomRpeSetFragmentBytes(enc, UBO_INDEX, addr, UBO_LEN);
        // vertex-table 槽 1 被 bytes 覆写——vbo 影子须同步作废（审计 B 项：
        // buffer/bytes 同占表槽，不戳则下次同参 vbo 绑定被误判 skip）。
        com.pixelonmetal.facade.PomDrawEngine.vboShadowInvalidate(UBO_INDEX);
        com.pixelonmetal.diag.PomHot.hit("uboFlush"); // 帧级：chunk UBO 实际下发
    }

    private static void putMat(int off, int loc) {
        Object v = loc >= 0 ? PomGl.uniformVal(loc) : null;
        if (v instanceof float[] f && f.length == 16) {
            for (int i = 0; i < 16; i++) UBO.putFloat(off + i * 4, f[i]);
        } else {
            for (int i = 0; i < 16; i++) UBO.putFloat(off + i * 4, i % 5 == 0 ? 1f : 0f);
        }
    }

    private static float scalar(int loc, float dflt) {
        Object v = loc >= 0 ? PomGl.uniformVal(loc) : null;
        return v instanceof Float f ? f : (v instanceof Integer i ? i : dflt);
    }

    private static float[] vec3(int loc) {
        Object v = loc >= 0 ? PomGl.uniformVal(loc) : null;
        return v instanceof float[] f && f.length >= 3 ? f : ZERO3;
    }

    private static float[] vec4(int loc, float dflt) {
        Object v = loc >= 0 ? PomGl.uniformVal(loc) : null;
        return v instanceof float[] f && f.length >= 4 ? f : ZERO4;
    }

    /** 诊断读口：CHUNK_FIRST dump 用（pack 后的 shadow 内容）。 */
    public static ByteBuffer dbgUbo() { return UBO; }

    private static final float[] ZERO3 = new float[3];
    private static final float[] ZERO4 = new float[4];

    // ------------------------------------------------------------------
    // MSL 源：与 block_layer_opaque.{vsh,fsh} + chunk_vertex/chunk_material/
    // fog.glsl 语义逐行对齐。两顶点入口共享 UBO 与 FS。
    // ------------------------------------------------------------------
    private static final String MSL = """
            #include <metal_stdlib>
            using namespace metal;

            struct PomChunkUBO {
                float4x4 proj;
                float4x4 mv;
                float4 regionShape;   // xyz=u_RegionOffset w=u_FogShape
                float4 fogColor;
                float4 fogParams;     // x=start y=end z=enabled
            };

            struct PomChunkOut {
                float4 pos [[position]];
                float4 color;
                float2 uv;
                float  mipBias;
                float  alphaCut;
                float  fogDist;
            };

            static inline float3 pom_section_translate(uint drawId) {
                uint3 rc = (uint3(drawId) >> uint3(5u, 0u, 2u)) & uint3(7u, 3u, 7u);
                return float3(rc) * 16.0f;
            }

            static inline float pom_mip_bias(uint mat) {
                return ((mat >> 0u) & 1u) != 0u ? 0.0f : -4.0f;
            }

            static inline float pom_alpha_cutoff(uint mat) {
                const float C[4] = {0.0f, 0.1f, 0.5f, 1.0f};
                return C[(mat >> 1u) & 3u];
            }

            static inline float4 pom_sample_light(texture2d<float> t, sampler s, uint2 uv) {
                float2 c = clamp(float2(uv) / 256.0f, float2(0.5f / 16.0f), float2(15.5f / 16.0f));
                return t.sample(s, c);
            }

            static inline PomChunkOut pom_fill(float3 pos, float4 vcolor, float2 uv,
                                               uint mat, constant PomChunkUBO& u) {
                PomChunkOut o;
                float4 p = u.proj * u.mv * float4(pos, 1.0);
                p.y = -p.y;                      // SPVC FLIP_VERTEX_Y 等价物
                p.z = (p.z + p.w) * 0.5f;        // FIXUP_DEPTH_CONVENTION：GL [-1,1]→Metal [0,1]
                o.pos = p;
                int shape = int(u.regionShape.w + 0.5f);
                o.fogDist = (shape == 1) ? max(length(pos.xz), abs(pos.y)) : length(pos);
                o.color = vcolor;
                o.uv = uv;
                o.mipBias = pom_mip_bias(mat);
                o.alphaCut = pom_alpha_cutoff(mat);
                return o;
            }

            // ---- COMPACT 20B ----
            struct VinC {
                ushort4 posId   [[attribute(0)]];
                float4  color   [[attribute(1)]];
                ushort2 texUv   [[attribute(2)]];
                ushort2 lightUv [[attribute(3)]];
            };

            vertex PomChunkOut pomChunkVS_compact(VinC in [[stage_in]],
                    constant PomChunkUBO& u [[buffer(1)]],
                    texture2d<float> lightTex [[texture(1)]],
                    sampler lightSmp [[sampler(1)]]) {
                float3 rel = float3(in.posId.xyz) * (32.0f / 65536.0f) - 8.0f;
                uint drawId = (uint(in.posId.w) >> 8u) & 0xFFu;
                uint mat    = uint(in.posId.w) & 0xFFu;
                float3 pos  = rel + u.regionShape.xyz + pom_section_translate(drawId);
                float4 lm   = pom_sample_light(lightTex, lightSmp, uint2(in.lightUv));
                float4 vc   = in.color * lm;
                float2 uv   = float2(in.texUv) * (1.0f / 32768.0f);
                return pom_fill(pos, vc, uv, mat, u);
            }

            // ---- VANILLA_LIKE 28B ----
            struct VinV {
                float3 pos    [[attribute(0)]];
                float4 color  [[attribute(1)]];
                float2 texUv  [[attribute(2)]];
                uint   packed [[attribute(3)]];
            };

            vertex PomChunkOut pomChunkVS_vanilla(VinV in [[stage_in]],
                    constant PomChunkUBO& u [[buffer(1)]],
                    texture2d<float> lightTex [[texture(1)]],
                    sampler lightSmp [[sampler(1)]]) {
                uint packed = in.packed & 0xFFFFu;
                uint mat    = packed & 0xFFu;
                uint drawId = (packed >> 8u) & 0xFFu;
                uint lv     = (in.packed >> 16u) & 0xFFFFu;
                uint2 luv   = uint2(lv & 0xFFu, (lv >> 8u) & 0xFFu);
                float3 pos  = in.pos + u.regionShape.xyz + pom_section_translate(drawId);
                float4 lm   = pom_sample_light(lightTex, lightSmp, luv);
                return pom_fill(pos, in.color * lm, in.texUv, mat, u);
            }

            fragment float4 pomChunkFS(PomChunkOut in [[stage_in]],
                    constant PomChunkUBO& u [[buffer(1)]],
                    texture2d<float> blockTex [[texture(0)]],
                    sampler blockSmp [[sampler(0)]]) {
                float4 c = blockTex.sample(blockSmp, in.uv, bias(in.mipBias));
                if (c.a < in.alphaCut) discard_fragment();
                c *= in.color; // USE_VANILLA_COLOR_FORMAT：AO 已在 CPU 侧烘进顶点色
                // _linearFog：fogParams.z=enabled；alpha 不参与混合（vendor fog.glsl）
                if (u.fogParams.z != 0.0f && in.fogDist > u.fogParams.x) {
                    float f = in.fogDist < u.fogParams.y
                        ? smoothstep(u.fogParams.x, u.fogParams.y, in.fogDist) : 1.0f;
                    c.rgb = mix(c.rgb, u.fogColor.rgb, f * u.fogColor.a);
                }
                return c;
            }
            """;
}
