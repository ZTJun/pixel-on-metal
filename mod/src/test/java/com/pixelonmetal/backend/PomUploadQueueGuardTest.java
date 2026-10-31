package com.pixelonmetal.backend;

import com.pixelonmetal.facade.PomFacade;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link PomUploadQueue} 入队侧守卫单测（P2-R1 blit 对界 + P2-M1 前置不变量）。
 *
 * 每条用例用全新队列实例——不碰 {@code PomFacade.UPLOADS} 共享静态，
 * pendingCount/stagingBytes 断言天然隔离。
 *
 * flush 的「再对界 + uploadStale」分支要求 cb≠0 且桥 READY
 * （{@code pomBlitBegin} 是 native）——由同目录
 * {@code PomUploadQueueFlushTest} 以 assumption 门控做真桥验证；
 * 本类只覆盖桥前可达的入队守卫。
 */
class PomUploadQueueGuardTest {

    private static ByteBuffer direct(int bytes) {
        return ByteBuffer.allocateDirect(Math.max(1, bytes));
    }

    // ==================== enqueueTex 入队守卫 ====================

    @Test
    void enqueueTex_rejectsDegenerateArgs() {
        PomUploadQueue q = new PomUploadQueue();
        q.enqueueTex(1, 0, 0, 0, 0, 4, direct(16), 16);      // w=0
        q.enqueueTex(1, 0, 0, 0, 4, 0, direct(16), 16);      // h=0
        q.enqueueTex(1, 0, 0, 0, 4, 4, direct(16), 0);       // rowBytes=0
        q.enqueueTex(1, 0, 0, 0, 4, 4, null, 16);            // src=null
        q.enqueueTex(1, 0, 0, 0, -2, 4, direct(16), 16);     // w<0
        assertEquals(0, q.pendingCount(), "退化参数全部拒收");
    }

    @Test
    void enqueueTex_copiesOutExactlyRowBytesTimesH() {
        // 拷出自持语义：enqueue 后立即按 min(rowBytes*h, remaining) 消费源位置，
        // 调用方随后释放/改写源内存安全（I-10/STB 裸指针生命周期前提）。
        PomUploadQueue q = new PomUploadQueue();
        ByteBuffer src = direct(128);                       // remaining=128
        q.enqueueTex(1, 0, 0, 0, 4, 4, src, 16);             // rowBytes*h=64
        assertEquals(64, src.remaining(), "消费恰 rowBytes*h=64");
        assertEquals(1, q.pendingCount());

        ByteBuffer short1 = direct(32);                     // 源比声明行距短
        q.enqueueTex(1, 0, 0, 0, 4, 4, short1, 16);          // min(64,32)=32
        assertEquals(0, short1.remaining(), "短源全量消费");
        assertEquals(2, q.pendingCount());
    }

    // ==================== enqueueBuf / enqueueBufHandle / enqueueBufCopy ====================

    @Test
    void enqueueBuf_rejectsDegenerateArgs() {
        PomUploadQueue q = new PomUploadQueue();
        q.enqueueBuf(1, 0, null);                            // src=null
        q.enqueueBuf(1, 0, ByteBuffer.allocateDirect(0));    // 真·空 buffer
        q.enqueueBuf(1, -8, direct(16));                     // dstOff<0
        assertEquals(0, q.pendingCount());
        q.enqueueBuf(7, 0, direct(16));
        assertEquals(1, q.pendingCount(), "合法入队+1");
    }

    @Test
    void enqueueBufHandle_boundsCheckAgainstDstSize() {
        // P2-R1：pomBlitCopyBufToBuf 的 Java 侧先验——dstOff+size>dstSize
        // 在 Metal 侧是校验炸而非报错，入队即拒。
        PomUploadQueue q = new PomUploadQueue();
        ByteBuffer src = direct(64);
        long srcAddr = MemoryUtil.memAddress(src);
        q.enqueueBufHandle(0xB0, 64, 48, srcAddr, 32);       // 48+32=80>64 → 拒
        q.enqueueBufHandle(0xB0, 64, -1, srcAddr, 8);        // dstOff<0
        q.enqueueBufHandle(0xB0, 64, 0, srcAddr, 0);         // size=0
        q.enqueueBufHandle(0xB0, 64, 0, srcAddr, -4);        // size<0
        q.enqueueBufHandle(0, 64, 0, srcAddr, 8);            // dstHandle=0
        q.enqueueBufHandle(0xB0, 64, 0, 0, 8);               // srcAddr=0
        assertEquals(0, q.pendingCount());
        q.enqueueBufHandle(0xB0, 64, 32, srcAddr, 32);       // 恰界 32+32=64 → 收
        assertEquals(1, q.pendingCount());
    }

    @Test
    void enqueueBufCopy_boundsCheckAgainstDstSize() {
        // GPU BufToBuf 同口径（零 staging 往返；enqueue 时对界是唯一防线）。
        PomUploadQueue q = new PomUploadQueue();
        q.enqueueBufCopy(0xA0, 0, 0xB0, 64, 48, 32);         // 48+32>64 → 拒
        q.enqueueBufCopy(0xA0, -8, 0xB0, 64, 0, 16);         // srcOff<0
        q.enqueueBufCopy(0xA0, 0, 0xB0, 64, -8, 16);         // dstOff<0
        q.enqueueBufCopy(0xA0, 0, 0xB0, 64, 0, 0);           // size=0
        q.enqueueBufCopy(0, 0, 0xB0, 64, 0, 16);             // srcHandle=0
        q.enqueueBufCopy(0xA0, 0, 0, 64, 0, 16);             // dstHandle=0
        assertEquals(0, q.pendingCount());
        q.enqueueBufCopy(0xA0, 8, 0xB0, 64, 48, 16);         // 恰界 48+16=64 → 收
        assertEquals(1, q.pendingCount());
    }

    // ==================== flush(0) 排空语义 ====================

    @Test
    void flushZeroCb_drainsPendingLists() {
        // cb=0（桥未 READY/帧未开）→ pending 全清不跨帧挂起（R4 保序的
        // 配套丢弃语义：下次 texImage 会重传）。
        PomUploadQueue q = new PomUploadQueue();
        q.enqueueTex(1, 0, 0, 0, 4, 4, direct(64), 16);
        q.enqueueBuf(2, 0, direct(16));
        assertEquals(2, q.pendingCount());
        q.flush(0);
        assertEquals(0, q.pendingCount());
    }

    @Test
    void stagingBytes_startsZero() {
        // 全新队列无 staging 占用（ensureCap 只在 flush 内惰性扩容）。
        assertEquals(0, new PomUploadQueue().stagingBytes());
    }

    // ==================== 全局 UPLOADS 实例可排空（facade 入队路径配套）====================

    @Test
    void facadeUploads_flushZeroDrainsToo() {
        PomFacade.UPLOADS.enqueueBuf(0x7F00_0100, 0, direct(16));
        PomFacade.UPLOADS.flush(0);     // cb=0 → 清空（与其他测试共享的静态实例复位）
        assertEquals(0, PomFacade.UPLOADS.pendingCount(),
                "facade 静态队列 flush(0) 后应排空");
    }
}
