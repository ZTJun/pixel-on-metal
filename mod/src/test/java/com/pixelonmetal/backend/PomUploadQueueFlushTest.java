package com.pixelonmetal.backend;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.facade.PomDrawEngine;
import com.pixelonmetal.facade.PomFacade;
import com.pixelonmetal.facade.PomStats;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * P2-M1「挂起上传 orphan 失效」的真桥验证（p2-robustness-guide §2.4 / M1）。
 *
 * 实现取的是「flush 时再对界」变体而非原指引的代数戳：Pending* 不记
 * 物化记录引用，flush 用 resolveTex/resolveBuf 解析 *当前* 记录并把
 * pending 尺寸对其 level 尺寸/dstCap 重判——orphan 到更小柄时旧尺寸
 * 数据丢弃 + {@code uploadStale} 计数（PomUploadQueue.java:181-208）。
 * 该路径要求 cb≠0 且 {@code PomBridge.state()==READY}
 * （{@code pomBlitBegin}/{@code pomEncEnd} 是 native）——libpom.dylib
 * 打包在 main resources（测试 classpath 可见），本机有 Metal device
 * 即真加载；不可用环境 assumption 跳过。
 *
 * 安全边界：注册进 TEXTURES/BUFFERS 的记录全部持 *真* 句柄——
 * release→deferRelease 入 I-10 环，测试末 onCommitted 真放；
 * 假柄（如 0xBEEF）进环会被 pomRelease 当野指针放 = 进程炸。
 */
class PomUploadQueueFlushTest {

    private static final int MTL_RGBA8 = 70;
    private static int nextId = 0x7F10_0000;
    private static int freshId() { return ++nextId; }

    private PomBridge.State savedState;
    private long queue, cb;
    private PomUploadQueue q;
    private final List<Integer> texIds = new ArrayList<>();
    private final List<Integer> bufIds = new ArrayList<>();

    @BeforeEach
    void openBridge() {
        savedState = PomBridge.state();
        assumeTrue(PomBridge.init(),
                "libpom.dylib 不可用或 Metal device 创建失败——跳过真桥测试");
        queue = PomBridge.pomCreateQueue(PomBridge.device());
        assumeTrue(queue != 0, "pomCreateQueue 失败");
        cb = PomBridge.pomCmdBegin(queue);
        assumeTrue(cb != 0, "pomCmdBegin 失败");
        q = new PomUploadQueue();
    }

    @AfterEach
    void closeBridge() throws Exception {
        // 1) 摘除测试记录（release→deferRelease；柄为真，环内安全）
        for (int id : texIds) PomFacade.TEXTURES.release(id);
        for (int id : bufIds) PomFacade.BUFFERS.release(id);
        texIds.clear();
        bufIds.clear();
        // 2) commit cb（编码过的 blit 在飞引用由 retainedReferences 兜底）
        if (cb != 0) PomBridge.pomCmdCommit(cb);
        cb = 0;
        // 3) I-10 环 4 桶轮换——本测试 deferRelease 的真柄全放
        for (int i = 0; i < 4; i++) PomDrawEngine.onCommitted();
        if (queue != 0) PomBridge.pomRelease(queue);
        queue = 0;
        // 4) 归还桥状态——本测试可能把 UNINIT/FAILED 推进到 READY；
        //    PomBridgeTest 的 init 失败断言依赖非 READY 前提，不还会串味。
        Field f = PomBridge.class.getDeclaredField("state");
        f.setAccessible(true);
        f.set(null, savedState);
    }

    private long newTex(int id, int w, int h, int mips) {
        long tex = PomBridge.pomTexCreate(PomBridge.device(), MTL_RGBA8,
                w, h, mips, 1, 5, 1);
        assumeTrue(tex != 0, "pomTexCreate 失败");
        return tex;
    }

    // ==================== M1：tex pending orphan 失效 ====================

    @Test
    void m1_texPendingOrphanedSmaller_staleDropped() {
        int id = freshId();
        texIds.add(id);
        PomFacade.TEXTURES.register(new PomTexture(id, newTex(id, 32, 32, 6), 32, 32, MTL_RGBA8, 6));
        // 入队 32x32 level0 上传（等价 enqueueTexUpload 产物，直控 rowBytes）
        q.enqueueTex(id, 0, 0, 0, 32, 32, ByteBuffer.allocateDirect(32 * 32 * 4), 32 * 4);
        assertEquals(1, q.pendingCount());
        // I-11 orphan：replace 先写回新柄（16x16）再释放旧——
        // GL 语义下 orphan 前挂起上传应随旧存储作废。
        PomFacade.TEXTURES.replace(new PomTexture(id, newTex(id, 16, 16, 5), 16, 16, MTL_RGBA8, 5));
        long stale0 = PomStats.get("uploadStale");
        q.flush(cb);
        assertEquals(1, PomStats.get("uploadStale") - stale0,
                "旧 32x32 pending 对新 16x16 柄越界 → uploadStale");
        assertEquals(0, q.pendingCount(), "stale 条目已消费（丢弃）");
    }

    @Test
    void m1_texPendingOrphanedLarger_stillEncodes() {
        // 对照组：orphan 到更大柄时 pending 仍对界 → 编码下发而非误杀。
        int id = freshId();
        texIds.add(id);
        PomFacade.TEXTURES.register(new PomTexture(id, newTex(id, 16, 16, 5), 16, 16, MTL_RGBA8, 5));
        q.enqueueTex(id, 0, 0, 0, 16, 16, ByteBuffer.allocateDirect(16 * 16 * 4), 16 * 4);
        PomFacade.TEXTURES.replace(new PomTexture(id, newTex(id, 32, 32, 6), 32, 32, MTL_RGBA8, 6));
        long stale0 = PomStats.get("uploadStale");
        q.flush(cb);
        assertEquals(0, PomStats.get("uploadStale") - stale0,
                "16x16 pending 对 32x32 新柄仍合界 → 不判 stale");
        assertEquals(0, q.pendingCount(), "合法条目已编码消费");
        assertTrue(q.stagingBytes() > 0, "staging 已实分配（编码真发生）");
    }

    @Test
    void m1_texPendingLevelRegionRechecked() {
        // level 维再对界：入队时按 level1（16x16）声明，orphan 后新柄
        // level1 只剩 8x8（32→16）→ 越界判 stale。
        int id = freshId();
        texIds.add(id);
        PomFacade.TEXTURES.register(new PomTexture(id, newTex(id, 32, 32, 6), 32, 32, MTL_RGBA8, 6));
        q.enqueueTex(id, 1, 0, 0, 16, 16, ByteBuffer.allocateDirect(16 * 16 * 4), 16 * 4);
        PomFacade.TEXTURES.replace(new PomTexture(id, newTex(id, 16, 16, 5), 16, 16, MTL_RGBA8, 5));
        long stale0 = PomStats.get("uploadStale");
        q.flush(cb);
        assertEquals(1, PomStats.get("uploadStale") - stale0);
        assertEquals(0, q.pendingCount());
    }

    // ==================== M1：buf pending dstCap 失效 ====================

    @Test
    void m1_bufPendingOrphanedSmaller_staleDropped() {
        int id = freshId();
        bufIds.add(id);
        long h1 = PomBridge.pomBufCreate(PomBridge.device(), 64, 0);
        assumeTrue(h1 != 0);
        PomFacade.BUFFERS.register(new PomBuffer(id, h1, 64));
        q.enqueueBuf(id, 0, ByteBuffer.allocateDirect(32));   // 32B 挂起写
        long h2 = PomBridge.pomBufCreate(PomBridge.device(), 16, 0);
        assumeTrue(h2 != 0);
        PomFacade.BUFFERS.replace(new PomBuffer(id, h2, 16)); // orphan 64→16B
        long stale0 = PomStats.get("uploadStale");
        q.flush(cb);
        assertEquals(1, PomStats.get("uploadStale") - stale0,
                "32B pending 对 16B 新柄 dstCap 越界 → uploadStale");
        assertEquals(0, q.pendingCount());
    }

    @Test
    void m1_bufPendingDstOffOverflow_staleDropped() {
        // dstOff 非零越界同样命中（同一条 dstCap 校验）。
        int id = freshId();
        bufIds.add(id);
        long h = PomBridge.pomBufCreate(PomBridge.device(), 64, 0);
        assumeTrue(h != 0);
        PomFacade.BUFFERS.register(new PomBuffer(id, h, 64));
        ByteBuffer src = ByteBuffer.allocateDirect(48);
        q.enqueueBuf(id, 32, src);                            // 32+48=80>64 → stale
        long stale0 = PomStats.get("uploadStale");
        q.flush(cb);
        assertEquals(1, PomStats.get("uploadStale") - stale0);
        assertEquals(0, q.pendingCount());
    }

    // ==================== 桥前提早退：cb=0 丢弃语义（非 stale）====================

    @Test
    void flushWithoutCb_dropsSilently() {
        // cb=0 → pending 全清但不计 stale（丢弃≠失效，R4 重传约定）。
        // 本用例不依赖 cb——桥已开只是为了让类级前置假设一致。
        PomUploadQueue local = new PomUploadQueue();
        local.enqueueTex(0x7F10_F000, 0, 0, 0, 4, 4,
                ByteBuffer.allocateDirect(64), 16);
        long stale0 = PomStats.get("uploadStale");
        local.flush(0);
        assertEquals(0, PomStats.get("uploadStale") - stale0);
        assertEquals(0, local.pendingCount());
    }
}
