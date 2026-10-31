package com.pixelonmetal.facade;

import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * fan→triangle 索引展开纯函数测试（PomDrawEngine.expandFanIndices，P1e §C#2）：
 * 源索引序列 v[0..count-1] → u32 三角索引 (v0,v[k+1],v[k+2])×(count-2)。
 * 纯裸指针实现，经 MemoryUtil 堆外内存验证（不触 JNI）。
 */
class PomFanExpandTest {

    private static ByteBuffer u16Src(int... vals) {
        ByteBuffer b = MemoryUtil.memAlloc(vals.length * 2);
        for (int i = 0; i < vals.length; i++) {
            MemoryUtil.memPutShort(MemoryUtil.memAddress(b) + i * 2L, (short) vals[i]);
        }
        return b;
    }

    private static ByteBuffer u32Src(int... vals) {
        ByteBuffer b = MemoryUtil.memAlloc(vals.length * 4);
        for (int i = 0; i < vals.length; i++) {
            MemoryUtil.memPutInt(MemoryUtil.memAddress(b) + i * 4L, vals[i]);
        }
        return b;
    }

    private static int[] expand(long srcPtr, int elem, int count, int dstCap) {
        ByteBuffer dst = MemoryUtil.memAlloc(Math.max(4, dstCap * 4));
        try {
            int n = PomDrawEngine.expandFanIndices(srcPtr, elem, count, MemoryUtil.memAddress(dst));
            int[] out = new int[n];
            for (int i = 0; i < n; i++) {
                out[i] = MemoryUtil.memGetInt(MemoryUtil.memAddress(dst) + i * 4L);
            }
            return out;
        } finally {
            MemoryUtil.memFree(dst);
        }
    }

    @Test
    void u16SequentialFan() {
        // vanilla sharedSequential：0..N-1 → (0,k+1,k+2)
        ByteBuffer src = u16Src(0, 1, 2, 3, 4);
        try {
            int[] out = expand(MemoryUtil.memAddress(src), 2, 5, 9);
            assertEquals(9, out.length);                       // 3 三角 × 3
            assertArrayEquals(new int[]{0, 1, 2, 0, 2, 3, 0, 3, 4}, out);
        } finally {
            MemoryUtil.memFree(src);
        }
    }

    @Test
    void u32NonSequentialFan() {
        // 非顺序索引缓冲（mod 侧可能）：展开必须跟随源值而非序号
        ByteBuffer src = u32Src(10, 30, 20, 40);
        try {
            int[] out = expand(MemoryUtil.memAddress(src), 4, 4, 6);
            assertEquals(6, out.length);
            assertEquals(10, out[0]); assertEquals(30, out[1]); assertEquals(20, out[2]);
            assertEquals(10, out[3]); assertEquals(20, out[4]); assertEquals(40, out[5]);
        } finally {
            MemoryUtil.memFree(src);
        }
    }

    @Test
    void minTriangleAndDegenerate() {
        ByteBuffer src = u16Src(7, 8, 9, 10);
        try {
            long p = MemoryUtil.memAddress(src);
            int[] out = expand(p, 2, 3, 3);           // 恰 3 顶点 → 单三角
            assertEquals(3, out.length);
            assertEquals(7, out[0]); assertEquals(8, out[1]); assertEquals(9, out[2]);
            assertEquals(0, PomDrawEngine.expandFanIndices(p, 2, 2, 0)); // <3 → 0
            assertEquals(0, PomDrawEngine.expandFanIndices(p, 4, 1, 0));
            assertEquals(0, PomDrawEngine.expandFanIndices(p, 2, 0, 0));
        } finally {
            MemoryUtil.memFree(src);
        }
    }

    @Test
    void u16UnsignedWiden() {
        // 65535 必须零扩展（memGetShort 符号位不得传染 u32 输出）
        ByteBuffer src = u16Src(0xFFFF, 1, 2);
        try {
            int[] out = expand(MemoryUtil.memAddress(src), 2, 3, 3);
            assertEquals(0xFFFF, out[0]);
            assertEquals(1, out[1]);
            assertEquals(2, out[2]);
        } finally {
            MemoryUtil.memFree(src);
        }
    }

    @Test
    void u32HighBitPreserved() {
        // u32 源最高位原样搬位（索引值按位模式语义，不做符号解释）
        ByteBuffer src = u32Src(0x80000000, 5, 6);
        try {
            int[] out = expand(MemoryUtil.memAddress(src), 4, 3, 3);
            assertEquals(0x80000000, out[0]);
            assertEquals(5, out[1]);
            assertEquals(6, out[2]);
        } finally {
            MemoryUtil.memFree(src);
        }
    }

    @Test
    void srcOffsetAppliedByCaller() {
        // drawElements 的 indices 字节偏移由调用方折进 srcIdx：ptr+off 起读
        ByteBuffer src = u16Src(7, 8, 9, 10, 11);
        try {
            long p = MemoryUtil.memAddress(src) + 2L * 2;    // off=4 → 自 v[2] 起
            int[] out = expand(p, 2, 3, 3);
            assertEquals(9, out[0]); assertEquals(10, out[1]); assertEquals(11, out[2]);
        } finally {
            MemoryUtil.memFree(src);
        }
    }
}
