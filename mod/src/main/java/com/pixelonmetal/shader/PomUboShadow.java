package com.pixelonmetal.shader;

import com.pixelonmetal.backend.PomBudget;
import com.pixelonmetal.bridge.PomBridge;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * UBO CPU 影子：按 std140 布局表把散值装箱进 direct ByteBuffer（uniform-strategies §3.1）。
 * flush(enc)：≤4KB 走 set*Bytes(index 29，每 stage 一次调用，R6.5-2)；
 * >4KB 走懒建 MTLBuffer + set*Buffer 兜底（R6.5-3，bridge ABI 已具备）。
 * 装箱规则：标量/vec → 直排；数组元素 stride=Field.elemStride；矩阵列优先、列距 16B。
 * 纯 NIO 实现，不 import MC 类——值源抽取在 PomPrograms（单测可直喂 buffer）。
 */
public final class PomUboShadow {
    /** set*Bytes 安全上限（Metal 文档口径 4KB）。 */
    private static final int BYTES_LIMIT = 4096;

    private final PomUboLayout layout;
    private final ByteBuffer buf;
    // >4KB 兜底：帧内 bump arena 按 cb 轮换（外部审计 M-1 残留缺口修正——
    // 单块跨帧 shared buffer 直写对在飞 cb 无保序，正中 D12 同款竞态）。
    // 同帧多次 flush 写 disjoint 切片，与 set*Bytes 的快照语义一致。
    private long bigArena = 0;
    private long bigArenaCb = -1;   // -1 区分「从未分配」与合法 cb=0
    private long bigArenaPtr = 0;
    private long bigArenaCap = 0;
    private long bigArenaOff = 0;
    private boolean dirty;

    public PomUboShadow(PomUboLayout layout) {
        this.layout = layout;
        // R2：GLSL-only uniform 槽位无值源——memCalloc 保证默认 0
        // （GL 语义 uniform 默认 0；memAlloc 残留内存会喂 NaN/极端值进 shader）。
        this.buf = MemoryUtil.memCalloc(Math.max(16, layout.size()));
    }

    public PomUboLayout layout() { return layout; }
    public ByteBuffer buffer() { return buf; }
    public boolean dirty() { return dirty; }

    /**
     * 写一字段：src 为 Uniform 值 buffer（rewind 后顺序读）。
     * @param intKind true 按 IntBuffer 读（Uniform type 0-3），false 按 FloatBuffer。
     */
    public void write(String name, IntBuffer ints, FloatBuffer floats, boolean intKind) {
        com.pixelonmetal.diag.PomHot.hit("uboWr");
        PomUboLayout.Field f = layout.field(name);
        if (f == null) return;
        if (intKind) {
            if (ints == null) return;
            ints.rewind();
            writeInts(f, ints);
        } else {
            if (floats == null) return;
            floats.rewind();
            writeFloats(f, floats);
        }
        dirty = true;
    }

    /** 直写 int[] 版本（CCL CCUniform cache 反射路径用）。 */
    public void writeInts(String name, int[] vals) {
        PomUboLayout.Field f = layout.field(name);
        if (f == null) return;
        writeInts(f, IntBuffer.wrap(vals));
        dirty = true;
    }

    /** 直写版本（测试与默认值路径用）：按 field 形状从 float[] 装箱。 */
    public void writeFloats(String name, float[] vals) {
        PomUboLayout.Field f = layout.field(name);
        if (f == null) return;
        writeFloats(f, FloatBuffer.wrap(vals));
        dirty = true;
    }

    private void writeFloats(PomUboLayout.Field f, FloatBuffer src) {
        for (int e = 0; e < f.arrayLen; e++) {
            for (int c = 0; c < f.cols; c++) {
                int off = f.offset + e * f.elemStride + c * 16;
                for (int k = 0; k < f.colFloats && src.hasRemaining(); k++) {
                    buf.putFloat(off + k * 4, src.get());
                }
            }
        }
    }

    private void writeInts(PomUboLayout.Field f, IntBuffer src) {
        for (int e = 0; e < f.arrayLen; e++) {
            for (int c = 0; c < f.cols; c++) {
                int off = f.offset + e * f.elemStride + c * 16;
                for (int k = 0; k < f.colFloats && src.hasRemaining(); k++) {
                    buf.putInt(off + k * 4, src.get());
                }
            }
        }
    }

    /**
     * 下发到 encoder：两 stage 各一次。≤4KB→set*Bytes；>4KB→帧内 bump arena
     * （按 cb 轮换；同帧各 flush 占 disjoint 切片，快照语义与 set*Bytes 对齐）。
     * @return true=已下发；false=桥未 READY/创建失败（静默跳过，P0 语义）。
     */
    public boolean flush(long enc) {
        if (enc == 0 || PomBridge.state() != PomBridge.State.READY) return false;
        int len = layout.size();
        if (len <= BYTES_LIMIT) {
            long addr = MemoryUtil.memAddress(buf);
            PomBridge.pomRpeSetVertexBytes(enc, PomGlslTransform.UBO_MSL_BUFFER, addr, len);
            PomBridge.pomRpeSetFragmentBytes(enc, PomGlslTransform.UBO_MSL_BUFFER, addr, len);
        } else {
            long cb = com.pixelonmetal.facade.PomFacade.currentCb;
            if (bigArenaCb != cb) {                       // cb 更替=帧边界 → arena 轮换
                if (bigArena != 0) PomBridge.pomRelease(bigArena); // encoder 保留至在飞 cb 结束
                bigArena = 0; bigArenaPtr = 0; bigArenaOff = 0;
                bigArenaCb = cb;
            } else if (bigArena != 0 && bigArenaOff + len > bigArenaCap) {
                PomBridge.pomRelease(bigArena);           // 帧内扩容同理安全（retainedReferences）
                bigArena = 0; bigArenaPtr = 0; bigArenaOff = 0;
                bigArenaCap *= 2;
            }
            if (bigArena == 0) {
                long cap = Math.max(len, bigArenaCap > 0 ? bigArenaCap : 65536);
                long h = PomBudget.allow(cap) ? PomBridge.pomBufCreate(PomBridge.device(), cap, 0) : 0;
                long p = h != 0 ? PomBridge.pomBufContents(h) : 0;
                if (h != 0) com.pixelonmetal.facade.PomStats.add("bufAlloc.ubo", cap);
                if (h == 0 || p == 0) { if (h != 0) PomBridge.pomRelease(h); return false; }
                bigArena = h; bigArenaPtr = p; bigArenaCap = cap;
            }
            long slice = bigArenaOff;
            MemoryUtil.memCopy(MemoryUtil.memAddress(buf), bigArenaPtr + slice, len);
            PomBridge.pomRpeSetVertexBuffer(enc, PomGlslTransform.UBO_MSL_BUFFER, bigArena, slice);
            PomBridge.pomRpeSetFragmentBuffer(enc, PomGlslTransform.UBO_MSL_BUFFER, bigArena, slice);
            bigArenaOff += align(len);
        }
        // vertex-table 槽 29 被 bytes/buffer 覆写——vbo 影子须同步作废
        // （审计 B 项：buffer/bytes 同占表槽，不戳则同参绑定被误判 skip）。
        com.pixelonmetal.facade.PomDrawEngine.vboShadowInvalidate(
                PomGlslTransform.UBO_MSL_BUFFER);
        dirty = false;
        com.pixelonmetal.diag.PomHot.hit("uboFlush"); // 帧级：UBO 实际下发（批量化读数）
        return true;
    }

    /** MTLBuffer 绑定位移对齐（256B 惯例——uniform 切片最保守值）。 */
    private static long align(long n) { return (n + 255) & ~255L; }

    /** 释放 direct buffer 与 arena（ShaderInstance.close 路径调）。 */
    public void release() {
        if (bigArena != 0) {
            if (PomBridge.state() == PomBridge.State.READY) PomBridge.pomRelease(bigArena);
            bigArena = 0; bigArenaCb = -1;
        }
        MemoryUtil.memFree(buf);
        dirty = false;
    }
}
