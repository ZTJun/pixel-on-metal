package com.pixelonmetal.compat;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.facade.PomDrawEngine;
import me.jellysquid.mods.sodium.client.gl.sync.GlFence;

/**
 * P2/m2：GlFence 替身——语义落地到 A1 SharedEvent。
 * 创建时捕获「下一提交序号」（committed+1）：本帧 cb 尾信号即完成时刻；
 * 桥未 READY 时视为恒完成（恒 signaled，防止 staging 回收路径死等）。
 * GlFence 的私有 id/disposed 字段不走 GL 路径，全部由本类覆写接管。
 */
public final class PomGlFence extends GlFence {
    private final long seq;
    private boolean deleted;

    public PomGlFence() {
        super(0L);                       // GlFence 构造纯存字段（无 GL 调用）
        this.seq = PomDrawEngine.nextSignalSeq();
    }

    @Override
    public boolean isCompleted() {
        if (deleted) return true;
        if (!PomGl.ready()) return true;
        long evt = PomDrawEngine.inflightEvent();
        return evt == 0 || PomBridge.pomEventValue(evt) >= seq;
    }

    @Override
    public void sync() { sync(Long.MAX_VALUE); }

    @Override
    public void sync(long timeoutNanos) {
        if (deleted || !PomGl.ready()) return;
        // I-29：帧中阻塞等未提交 seq 会死锁——先强制提交本帧 cb 再等。
        PomDrawEngine.flushForWait(seq);
        long evt = PomDrawEngine.inflightEvent();
        if (evt == 0) return;
        PomBridge.pomEventWait(evt, seq, timeoutNanos == Long.MAX_VALUE
                ? 5000 : Math.max(1, timeoutNanos / 1_000_000));
    }

    @Override
    public void delete() { deleted = true; }
}
