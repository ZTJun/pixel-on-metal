package com.pixelonmetal.diag;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.facade.PomFacade;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * I-26 toast 半透明离线复现（真 Metal，无 MC 依赖）：
 * 合成 256×256 toasts 式纹理（bar0=33/33/33、bar1=222/222/222、bar2=8/44/76、
 * bar3=222、余=255 白），mips=9 满链但只传 L0——复刻 materializeTex
 * 「mip1-8 分配未初始化」形态。真 position_tex MSL（dump 产物内嵌）画
 * 全屏 quad，读回主色判定采样路径。
 *
 * 判读：
 * - A(mip=off,uv 正确)=222：链正确性基线
 * - B(mip=linear,uv 正确)=222：放大采样不触 mip——若 A/B 都 222，
 *   则运行期 bug 若成立必伴 uv 异常（dump 的 uv= 字段是关键证据）
 * - C(mip=linear,uv 宽跨度 0.125→1.0)：强制 minify→lod>0→采未初始化 mip——
 *   输出非 222 即「未初始化 mip 可被采到」实锤；若呈均匀 ~160 灰更是
 *   直接对上运行期 (163,162,168) 形态
 * - D(mip=linear,uv 0→1 全图)：深度 minify 垃圾直采对照
 *
 * 运行：./gradlew :mod:test --tests PomToastReproTest
 * 需要 libpom.dylib（mod/build/resources/main/natives/ 或 -Dpom.natives.dir）。
 */
class PomToastReproTest {

    private static final int RT_W = 256, RT_H = 128;

    /** dump 产物 position_tex.vsh.msl 原样（PomGlslTransform 输出，矩阵=UBO _m0*_m1）。 */
    private static final String VSH =
            "#include <metal_stdlib>\n#include <simd/simd.h>\nusing namespace metal;\n"
            + "struct _17 { float4x4 _m0; float4x4 _m1; float4 _m2; };\n"
            + "struct main0_out { float2 m_41 [[user(locn0)]]; float4 gl_Position [[position]]; };\n"
            + "struct main0_in { float3 m_29 [[attribute(0)]]; float2 m_43 [[attribute(1)]]; };\n"
            + "vertex main0_out main0(main0_in in [[stage_in]], constant _17& _19 [[buffer(29)]]) {\n"
            + "  main0_out out = {};\n"
            + "  out.gl_Position = (_19._m1 * _19._m0) * float4(in.m_29, 1.0);\n"
            + "  out.m_41 = in.m_43;\n"
            + "  out.gl_Position.z = (out.gl_Position.z + out.gl_Position.w) * 0.5;\n"
            + "  out.gl_Position.y = -(out.gl_Position.y);\n"
            + "  return out;\n}\n";

    /** dump 产物 position_tex.fsh.msl 原样（sample×_m2，a==0 discard）。 */
    private static final String FSH =
            "#include <metal_stdlib>\n#include <simd/simd.h>\nusing namespace metal;\n"
            + "struct _35 { float4x4 _m0; float4x4 _m1; float4 _m2; };\n"
            + "struct main0_out { float4 m_32 [[color(0)]]; };\n"
            + "struct main0_in { float2 m_17 [[user(locn0)]]; };\n"
            + "fragment main0_out main0(main0_in in [[stage_in]], constant _35& _37 [[buffer(29)]],\n"
            + "    texture2d<float> _13 [[texture(0)]], sampler _13Smplr [[sampler(0)]]) {\n"
            + "  main0_out out = {};\n"
            + "  float4 _19 = _13.sample(_13Smplr, in.m_17);\n"
            + "  if (_19.w == 0.0) { discard_fragment(); }\n"
            + "  out.m_32 = _19 * _37._m2;\n"
            + "  return out;\n}\n";

    private static PomBridge.State savedState;
    private static String savedNativesDir;

    @BeforeAll
    static void init() {
        savedState = PomBridge.state();
        savedNativesDir = System.getProperty("pom.natives.dir");
        Path[] cands = {
                Path.of("build/resources/main/natives"),
                Path.of("mod/build/resources/main/natives"),
                Path.of("src/main/resources/natives"),
                Path.of("mod/src/main/resources/natives")};
        boolean found = false;
        for (Path p : cands) {
            if (Files.isRegularFile(p.resolve("libpom.dylib"))) {
                System.setProperty("pom.natives.dir", p.toAbsolutePath().toString());
                found = true;
                break;
            }
        }
        assumeTrue(found, "libpom.dylib 不存在——跳过真 Metal 复现");
        assumeTrue(PomBridge.init(), "桥初始化失败: " + PomBridge.pomLastErrorMessage());
    }

    @AfterAll
    static void report() throws Exception {
        // 结果已通过 stdout markKV 双通道落（PomState 在 dev 环境可用）。
        // 桥状态归还（同 PomUploadQueueFlushTest.openBridge/closeBridge 约定）：
        // 本测试把 UNINIT/FAILED 推进到 READY，不还会串味——下游
        // PomShaderChainTest「未 READY 物化返 0」断言、PomUboShadowTest
        // flush(12345) 假柄负例都依赖非 READY 前提（后者 READY 下会直落
        // pomObj(0x3039) 崩 JVM——已实测）。
        if (savedNativesDir == null) System.clearProperty("pom.natives.dir");
        else System.setProperty("pom.natives.dir", savedNativesDir);
        java.lang.reflect.Field f = PomBridge.class.getDeclaredField("state");
        f.setAccessible(true);
        f.set(null, savedState);
    }

    /**
     * I-26 修复验证：materializeTex 按 MAX_LEVEL 影子钳链长——
     * vanilla prepareImage 先写 MAX_LEVEL 再 texImage，GUI 纹理(=0)应得单级实体；
     * 图集(=4)得 5 级；无影子按 GL 默认 1000 保持满链（9 for 256²）。
     */
    @Test
    void materializeMipsClamp() {
        assumeTrue(PomBridge.state() == PomBridge.State.READY, "桥未就绪");
        int base = 0x7E5700;                       // 测试专用 GL id 段，与运行时错位
        try {
            PomFacade.texParam(base + 1, 33085, 0);          // MAX_LEVEL=0（GUI 纹形态）
            assertTrue(PomFacade.materializeTex(base + 1, 256, 256, 6408, 5121));
            assertEquals(1, PomFacade.TEXTURES.get(base + 1).mipLevels(),
                    "MAX_LEVEL=0 → 单级实体（vanilla GL 无 mip 存储）");

            PomFacade.texParam(base + 2, 33085, 4);          // MAX_LEVEL=4（图集形态）
            assertTrue(PomFacade.materializeTex(base + 2, 256, 256, 6408, 5121));
            assertEquals(5, PomFacade.TEXTURES.get(base + 2).mipLevels(),
                    "MAX_LEVEL=4 → 5 级（0..4）");

            // 无影子（mod 直调 GL 形态）→ GL 默认 MAX_LEVEL=1000 → 满链
            assertTrue(PomFacade.materializeTex(base + 3, 256, 256, 6408, 5121));
            assertEquals(9, PomFacade.TEXTURES.get(base + 3).mipLevels(),
                    "无影子 → 满链 9（256²→log2+1），保 level>0 上传能力");
            PomState.markKV("TOAST_CLAMP", "lvl0=1 lvl4=5 none=9");
        } finally {
            for (int i = 1; i <= 3; i++) {
                PomFacade.TEXTURES.release(base + i);   // 释句柄+摘表一体
                PomFacade.dropTexParams(base + i);
            }
        }
    }

    /** RGBA8888 合成 toasts 纹理像素（bar 布局对齐 texdump-1107296576 实测）。 */
    private static ByteBuffer toastPixels() {
        ByteBuffer px = MemoryUtil.memAlloc(256 * 256 * 4);
        for (int y = 0; y < 256; y++) {
            int r, g, b;
            if (y < 32) { r = g = b = 33; }
            else if (y < 64) { r = g = b = 222; }
            else if (y < 96) { r = 8; g = 44; b = 76; }
            else if (y < 128) { r = g = b = 222; }
            else { r = g = b = 255; }
            for (int x = 0; x < 256; x++) {
                int i = (y * 256 + x) * 4;
                px.put(i, (byte) r).put(i + 1, (byte) g).put(i + 2, (byte) b).put(i + 3, (byte) 255);
            }
        }
        return px;
    }

    /** UBO 144B：identity ProjMat + identity ModelViewMat + ColorModulator(1,1,1,1)。 */
    private static ByteBuffer ubo() {
        ByteBuffer u = MemoryUtil.memCalloc(144).order(ByteOrder.nativeOrder());
        for (int m = 0; m < 2; m++) {
            int base = m * 64;
            u.putFloat(base, 1f).putFloat(base + 20, 1f)
                    .putFloat(base + 40, 1f).putFloat(base + 60, 1f);
        }
        u.putFloat(128, 1f).putFloat(132, 1f).putFloat(136, 1f).putFloat(140, 1f);
        return u;
    }

    /** quad vbo：pos3f+uv2f stride20，全屏 x/y∈[-1,1]（vsh 内 y 翻转由它管）。 */
    private static ByteBuffer quadVbo(float u0, float v0, float u1, float v1) {
        ByteBuffer v = MemoryUtil.memAlloc(4 * 20).order(ByteOrder.nativeOrder());
        float[][] verts = {
                {-1f, -1f, 0f, u0, v0},
                {1f, -1f, 0f, u1, v0},
                {1f, 1f, 0f, u1, v1},
                {-1f, 1f, 0f, u0, v1}};
        for (float[] q : verts) for (float f : q) v.putFloat(f);
        v.flip();
        return v;
    }

    /** 单场景 draw→readback→主色（中心 32×32 均值）。 */
    private static int[] drawOnce(int mipMode, float u0, float v0, float u1, float v1,
                                  long srcTex, long queue, long vfn, long ffn, long rps, long vd) {
        long rt = 0, pd = 0, rpe = 0, cb = 0, rb = 0, vbo = 0, ib = 0, smp = 0;
        try {
            long dev = PomBridge.device();
            rt = PomBridge.pomTexCreate(dev, 70, RT_W, RT_H, 1, 1, 5, 1);
            vbo = PomBridge.pomBufCreate(dev, 80, 0);
            ib = PomBridge.pomBufCreate(dev, 12, 0);
            // vanilla 预期 sampler=min,mag=NEAREST(0)；失守形态=min NEAREST+mip LINEAR
            smp = PomBridge.pomSamplerCreate(dev, 0, 0, mipMode, 0, 0, 0, 0f, 1000f);
            if (rt == 0 || vbo == 0 || ib == 0 || smp == 0) fail("alloc");

            ByteBuffer vb = quadVbo(u0, v0, u1, v1);
            ByteBuffer ibb = MemoryUtil.memAlloc(12).order(ByteOrder.nativeOrder());
            ibb.putShort(0, (short) 0).putShort(2, (short) 1).putShort(4, (short) 2)
                    .putShort(6, (short) 2).putShort(8, (short) 3).putShort(10, (short) 0);
            ByteBuffer ub = ubo();
            PomBridge.pomBufUpload(vbo, MemoryUtil.memAddress(vb), 80, 0);
            PomBridge.pomBufUpload(ib, MemoryUtil.memAddress(ibb), 12, 0);

            cb = PomBridge.pomCmdBegin(queue);
            pd = PomBridge.pomPassDescCreate();
            PomBridge.pomPassSetColor(pd, 0, rt, 2, 1, 0, 0, 0.0, 0.0, 0.0, 1.0);
            rpe = PomBridge.pomRpeBegin(cb, pd);
            PomBridge.pomRpeSetPipeline(rpe, rps);
            PomBridge.pomRpeSetVertexBuffer(rpe, 0, vbo, 0);
            PomBridge.pomRpeSetVertexBytes(rpe, 29, MemoryUtil.memAddress(ub), 144);
            PomBridge.pomRpeSetFragmentBytes(rpe, 29, MemoryUtil.memAddress(ub), 144);
            PomBridge.pomRpeSetFragmentTexture(rpe, 0, srcTex);
            PomBridge.pomRpeSetFragmentSampler(rpe, 0, smp);
            PomBridge.pomRpeSetViewport(rpe, 0, 0, RT_W, RT_H, 0, 1);
            PomBridge.pomRpeDrawIndexed(rpe, 3, 0, ib, 0, 6); // prim=3(TRIANGLE) u16
            PomBridge.pomEncEnd(rpe); rpe = 0;
            PomBridge.pomCmdCommit(cb); cb = 0;

            rb = PomBridge.pomTexReadback(queue, rt, 0);
            long ptr = PomBridge.pomBufContents(rb);
            int cx0 = RT_W / 2 - 16, cy0 = RT_H / 2 - 16;
            long sr = 0, sg = 0, sb = 0, sa = 0; int n = 0;
            for (int y = cy0; y < cy0 + 32; y++) for (int x = cx0; x < cx0 + 32; x++) {
                int px = MemoryUtil.memGetInt(ptr + ((long) y * RT_W + x) * 4);
                sb += px & 0xFF; sg += (px >>> 8) & 0xFF;
                sr += (px >>> 16) & 0xFF; sa += (px >>> 24) & 0xFF; n++;
            }
            MemoryUtil.memFree(vb); MemoryUtil.memFree(ibb); MemoryUtil.memFree(ub);
            return new int[]{(int) (sb / n), (int) (sg / n), (int) (sr / n), (int) (sa / n)};
        } finally {
            if (rpe != 0) PomBridge.pomEncEnd(rpe);
            if (cb != 0) PomBridge.pomCmdCommit(cb);
            for (long h : new long[]{rb, smp, ib, vbo, pd, rt})
                if (h != 0) PomBridge.pomRelease(h);
        }
    }

    @Test
    void toastSampleMatrix() {
        long dev = PomBridge.device();
        long srcTex = 0, queue = 0, libV = 0, libF = 0, vfn = 0, ffn = 0, rps = 0, vd = 0;
        try {
            queue = PomBridge.pomCreateQueue(dev);
            // storage=1(private)——对齐 materializeTex 实参；shared 纹理的未初始化
            // mip 可能被清零，private 才承载「残影垃圾」形态
            srcTex = PomBridge.pomTexCreate(dev, 70, 256, 256, 9, 1, 5, 1);
            ByteBuffer px = toastPixels();
            long stage = PomBridge.pomBufCreate(dev, 256 * 256 * 4, 0);
            PomBridge.pomBufUpload(stage, MemoryUtil.memAddress(px), 256 * 256 * 4, 0);
            MemoryUtil.memFree(px);
            // staging blit → L0（对齐 enqueueTexUpload 的真实上传链）
            long cb0 = PomBridge.pomCmdBegin(queue);
            long blit = PomBridge.pomBlitBegin(cb0);
            PomBridge.pomBlitCopyBufToTex(blit, stage, srcTex, 0, 0, 0,
                    256, 256, 0, 256 * 4);
            PomBridge.pomEncEnd(blit);
            PomBridge.pomCmdCommit(cb0);
            PomBridge.pomRelease(stage);

            // 两 stage 的 MSL 函数同名 main0——必须拆两个 MTLLibrary
            libV = PomBridge.pomLibCreate(dev, VSH);
            libF = PomBridge.pomLibCreate(dev, FSH);
            vfn = PomBridge.pomFnCreate(libV, "main0");
            ffn = PomBridge.pomFnCreate(libF, "main0");
            assertTrue(vfn != 0 && ffn != 0, "fn create: " + PomBridge.pomLastErrorMessage());

            // vtxDesc：attribs {fmt,off,buf} FLOAT3@0 + FLOAT2@12；layouts {0,20,0}
            ByteBuffer desc = MemoryUtil.memAlloc(9 * 4).order(ByteOrder.nativeOrder());
            desc.putInt(30).putInt(0).putInt(0)   // attr0 f30(FLOAT3) @0 buf0
                    .putInt(29).putInt(12).putInt(0) // attr1 f29(FLOAT2) @12 buf0
                    .putInt(0).putInt(20).putInt(0); // layout0 stride20 perVertex
            desc.flip();
            long base = MemoryUtil.memAddress(desc);
            vd = PomBridge.pomVtxDescCreate(2, base, 1, base + 24);
            assertTrue(vd != 0, "vtxDesc: " + PomBridge.pomLastErrorMessage());

            // blendPacked：blend=1 src=SRC_ALPHA(4) dst=1MSA(5) eq=ADD
            //             srcA=ONE(1) dstA=ZERO(0) eqA=ADD mask=15 —— 与 dump 一致
            long blend = 1 | (4L << 1) | (5L << 5) | (0L << 9) | (1L << 12)
                    | (0L << 16) | (0L << 20) | (15L << 23);
            rps = PomBridge.pomRpsCreate(dev, vfn, ffn, blend, vd, 70, 0, 0);
            assertTrue(rps != 0, "rps: " + PomBridge.pomLastErrorMessage());

            // A：mip=off + uv 正确（light toast v 0.125→0.25）
            int[] a = drawOnce(0, 0f, 0.125f, 0.625f, 0.25f, srcTex, queue, vfn, ffn, rps, vd);
            // B：mip=linear + uv 正确（放大 → 应只采 L0）
            int[] b = drawOnce(2, 0f, 0.125f, 0.625f, 0.25f, srcTex, queue, vfn, ffn, rps, vd);
            // C：mip=linear + v 宽跨度（0.125→1.0，v 向 minify → lod>0）
            int[] c = drawOnce(2, 0f, 0.125f, 0.625f, 1.0f, srcTex, queue, vfn, ffn, rps, vd);
            // D：mip=linear + 全图采样（重 minify → 深 mip 垃圾直采对照）
            int[] d = drawOnce(2, 0f, 0f, 1f, 1f, srcTex, queue, vfn, ffn, rps, vd);

            System.out.printf("[TOAST-REPRO] A(mipoff,uv ok)=%d,%d,%d,%d%n", a[0], a[1], a[2], a[3]);
            System.out.printf("[TOAST-REPRO] B(miplin,uv ok)=%d,%d,%d,%d%n", b[0], b[1], b[2], b[3]);
            System.out.printf("[TOAST-REPRO] C(miplin,wide v)=%d,%d,%d,%d%n", c[0], c[1], c[2], c[3]);
            System.out.printf("[TOAST-REPRO] D(miplin,full)=%d,%d,%d,%d%n", d[0], d[1], d[2], d[3]);
            PomState.markKV("TOAST_REPRO", String.format(
                    "A=%d,%d,%d B=%d,%d,%d C=%d,%d,%d D=%d,%d,%d",
                    a[0], a[1], a[2], b[0], b[1], b[2], c[0], c[1], c[2], d[0], d[1], d[2]));

            // A/B 必须 ≈222（bar1 内容）——否则链本身有缺陷
            assertTrue(Math.abs(a[0] - 222) < 4 && Math.abs(a[1] - 222) < 4,
                    "A 基线失败: " + a[0] + "," + a[1]);
            assertTrue(Math.abs(b[0] - 222) < 4 && Math.abs(b[1] - 222) < 4,
                    "B mip-on 放大应采 L0: " + b[0] + "," + b[1]);
            // C/D 是观察项不断言——值落盘供比对（若非 222 → 未初始化 mip 可达实锤）
        } finally {
            for (long h : new long[]{rps, vd, ffn, vfn, libF, libV, srcTex, queue})
                if (h != 0) PomBridge.pomRelease(h);
        }
    }
}
