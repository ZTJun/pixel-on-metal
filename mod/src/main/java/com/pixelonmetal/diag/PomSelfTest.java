package com.pixelonmetal.diag;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.shader.PomLogicOp;
import org.lwjgl.system.MemoryUtil;

/**
 * 自检通道（与游戏渲染内容完全解耦）：
 * 自建 64×64 tex → render pass clear 到已知色 → pomTexReadback →
 * Java 读 staging buf 算通道均值 → |期望−实际|<8 → SELFTEST_OK / SELFTEST_FAIL stage=...
 *
 * runLogicOp：I-17 逻辑运算链实证——base MSL 经 PomLogicOp.variantMsl 真变换、
 * 真编译，画一个 src=(0,0,255) 三角覆盖已知 dst，读回验算 src|~dst（8bit 定点）。
 * 纯探测无残留（tex/lib/fn/rps 全放），LOGICOP_SELFTEST_OK/FAIL 落 markKV。
 */
public final class PomSelfTest {

    // clear 目标色（RGBA）：BGRA 字节序下期望 B≈230 G≈153 R≈51
    private static final double CR = 0.2, CG = 0.6, CB = 0.9, CA = 1.0;
    // logicOp 自检 dst 色（RGB）：src=(0,0,255) | ~dst 期望 (255-DR, 255-DG, 255)
    private static final double DR = 0.20, DG = 0.40, DB = 0.60, DA = 1.0;
    private static final int W = 64, H = 64;

    /** 与 dump 的 position_color 同构的 base MSL（vertex 段送 src 蓝，只验 fragment 链）。 */
    private static final String BASE_MSL =
            "#include <metal_stdlib>\n"
            + "using namespace metal;\n"
            + "struct main0_out { float4 fragColor [[color(0)]]; };\n"
            + "struct main0_in  { float4 vertexColor [[user(locn0)]]; };\n"
            + "struct TVOut { float4 pos [[position]]; float4 vertexColor [[user(locn0)]]; };\n"
            + "vertex TVOut tv0(uint vid [[vertex_id]]) {\n"
            + "    // 全屏三角 (-1,-1)(3,-1)(-1,3)：单三角形铺满整个 attachment，\n"
            + "    // 否则半覆盖读回均值=（正确值+dst)/2 会被误判为混合错误（实测教训）。\n"
            + "    float2 p = float2(vid==1 ? 3.0 : -1.0, vid==2 ? 3.0 : -1.0);\n"
            + "    TVOut o; o.pos = float4(p,0,1); o.vertexColor = float4(0,0,1,1); return o;\n"
            + "}\n"
            + "fragment main0_out main0(main0_in in [[stage_in]])\n"
            + "{\n"
            + "    main0_out out = {};\n"
            + "    float4 color = in.vertexColor;\n"
            + "    if (color.w == 0.0) { discard_fragment(); }\n"
            + "    out.fragColor = color;\n"
            + "    return out;\n"
            + "}\n";

    private PomSelfTest() {}

    public static boolean runOnce() {
        long tex = 0, queue = 0, cb = 0, pd = 0, rpe = 0, buf = 0;
        try {
            long dev = PomBridge.device();
            if (dev == 0) return fail("device");
            // fmt=80(bgra8Unorm) usage=5(shaderRead|renderTarget)
            tex = PomBridge.pomTexCreate(dev, 80, W, H, 1, 1, 5, 1);
            if (tex == 0) return fail("texCreate");
            queue = PomBridge.pomCreateQueue(dev);
            if (queue == 0) return fail("createQueue");
            cb = PomBridge.pomCmdBegin(queue);
            pd = PomBridge.pomPassDescCreate();
            if (cb == 0 || pd == 0) return fail("passSetup");
            // load=2(clear) store=1(store)
            PomBridge.pomPassSetColor(pd, 0, tex, 2, 1, 0, 0, CR, CG, CB, CA);
            rpe = PomBridge.pomRpeBegin(cb, pd);
            if (rpe == 0) return fail("rpeBegin");
            PomBridge.pomEncEnd(rpe);
            rpe = 0;
            PomBridge.pomCmdCommit(cb);
            cb = 0;

            buf = PomBridge.pomTexReadback(queue, tex, 0);
            if (buf == 0) return fail("readback");
            long ptr = PomBridge.pomBufContents(buf);
            if (ptr == 0) return fail("bufContents");

            long sr = 0, sg = 0, sb = 0;
            int n = W * H;
            for (int i = 0; i < n; i++) {
                int px = MemoryUtil.memGetInt(ptr + (long) i * 4);
                sb += px & 0xFF;
                sg += (px >>> 8) & 0xFF;
                sr += (px >>> 16) & 0xFF;
            }
            int mr = (int) (sr / n), mg = (int) (sg / n), mb = (int) (sb / n);
            int er = (int) (CR * 255), eg = (int) (CG * 255), eb = (int) (CB * 255);
            if (Math.abs(mr - er) > 8 || Math.abs(mg - eg) > 8 || Math.abs(mb - eb) > 8) {
                return fail("pixels r=" + mr + " g=" + mg + " b=" + mb);
            }
            PomState.markKV("SELFTEST_OK", "r=" + mr + " g=" + mg + " b=" + mb);
            return true;
        } catch (Throwable t) {
            return fail("exception " + t);
        } finally {
            if (rpe != 0) PomBridge.pomEncEnd(rpe);
            if (cb != 0) PomBridge.pomCmdCommit(cb);
            if (pd != 0) PomBridge.pomRelease(pd);
            if (buf != 0) PomBridge.pomRelease(buf);
            if (queue != 0) PomBridge.pomRelease(queue);
            if (tex != 0) PomBridge.pomRelease(tex);
        }
    }

    /**
     * I-17 逻辑运算链自检：variantMsl 真变换 → 真编译 → clear dst →
     * src=(0,0,255) 三角 draw → 读回验算 src|~dst = (255-DR,255-DG,255)。
     * attach 后一次性运行（无残留）。
     */
    public static boolean runLogicOp() {
        long tex = 0, queue = 0, cb = 0, pd = 0, rpe = 0, buf = 0,
                ib = 0, lib = 0, vfn = 0, ffn = 0, rps = 0;
        try {
            long dev = PomBridge.device();
            if (dev == 0) return lfail("device");
            tex = PomBridge.pomTexCreate(dev, 80, W, H, 1, 1, 5, 1);
            queue = PomBridge.pomCreateQueue(dev);
            if (tex == 0 || queue == 0) return lfail("setup");

            String variant = PomLogicOp.variantMsl(BASE_MSL, PomLogicOp.GL_OR_REVERSE);
            if (variant == null) return lfail("variantMsl");
            lib = PomBridge.pomLibCreate(dev, variant);
            if (lib == 0) return lfail("lib " + lastErr());
            vfn = PomBridge.pomFnCreate(lib, "tv0");
            ffn = PomBridge.pomFnCreate(lib, "main0");
            if (vfn == 0 || ffn == 0) return lfail("fn");
            rps = PomBridge.pomRpsCreate(dev, vfn, ffn, 0, 0, 80, 0, 0);
            if (rps == 0) return lfail("rps " + lastErr());

            ib = PomBridge.pomBufCreate(dev, 6, 0);
            if (ib == 0) return lfail("ib");
            java.nio.ByteBuffer idx = MemoryUtil.memAlloc(6);
            try {
                idx.putShort(0, (short) 0).putShort(2, (short) 1).putShort(4, (short) 2);
                PomBridge.pomBufUpload(ib, MemoryUtil.memAddress(idx), 6, 0);
            } finally {
                MemoryUtil.memFree(idx);
            }

            cb = PomBridge.pomCmdBegin(queue);
            pd = PomBridge.pomPassDescCreate();
            if (cb == 0 || pd == 0) return lfail("passSetup");
            // load=2(clear) 载入 dst 底色；pom_dst 应取到该色
            PomBridge.pomPassSetColor(pd, 0, tex, 2, 1, 0, 0, DR, DG, DB, DA);
            rpe = PomBridge.pomRpeBegin(cb, pd);
            if (rpe == 0) return lfail("rpeBegin");
            PomBridge.pomRpeSetPipeline(rpe, rps);
            PomBridge.pomRpeDrawIndexed(rpe, 3, 0, ib, 0, 3); // triangle, uint16 idx
            PomBridge.pomEncEnd(rpe);
            rpe = 0;
            PomBridge.pomCmdCommit(cb);
            cb = 0;

            buf = PomBridge.pomTexReadback(queue, tex, 0);
            if (buf == 0) return lfail("readback");
            long ptr = PomBridge.pomBufContents(buf);
            if (ptr == 0) return lfail("bufContents");

            long sr = 0, sg = 0, sb = 0;
            int n = W * H;
            for (int i = 0; i < n; i++) {
                int px = MemoryUtil.memGetInt(ptr + (long) i * 4);
                sb += px & 0xFF;
                sg += (px >>> 8) & 0xFF;
                sr += (px >>> 16) & 0xFF;
            }
            int mr = (int) (sr / n), mg = (int) (sg / n), mb = (int) (sb / n);
            int er = 255 - (int) (DR * 255), eg = 255 - (int) (DG * 255), eb = 255;
            if (Math.abs(mr - er) > 8 || Math.abs(mg - eg) > 8 || Math.abs(mb - eb) > 8) {
                return lfail("pixels r=" + mr + " g=" + mg + " b=" + mb
                        + " exp=" + er + "," + eg + "," + eb);
            }
            PomState.markKV("LOGICOP_SELFTEST_OK", "r=" + mr + " g=" + mg + " b=" + mb);
            return true;
        } catch (Throwable t) {
            return lfail("exception " + t);
        } finally {
            if (rpe != 0) PomBridge.pomEncEnd(rpe);
            if (cb != 0) PomBridge.pomCmdCommit(cb);
            if (pd != 0) PomBridge.pomRelease(pd);
            if (buf != 0) PomBridge.pomRelease(buf);
            if (ib != 0) PomBridge.pomRelease(ib);
            if (rps != 0) PomBridge.pomRelease(rps);
            if (ffn != 0) PomBridge.pomRelease(ffn);
            if (vfn != 0) PomBridge.pomRelease(vfn);
            if (lib != 0) PomBridge.pomRelease(lib);
            if (queue != 0) PomBridge.pomRelease(queue);
            if (tex != 0) PomBridge.pomRelease(tex);
        }
    }

    private static boolean lfail(String stage) {
        PomState.markKV("LOGICOP_SELFTEST_FAIL", "stage=" + stage + " err=" + lastErr());
        return false;
    }

    private static boolean fail(String stage) {
        PomState.markKV("SELFTEST_FAIL", "stage=" + stage + " err=" + lastErr());
        return false;
    }

    private static String lastErr() {
        try {
            return PomBridge.pomLastErrorMessage();
        } catch (Throwable t) {
            return "?";
        }
    }
}
