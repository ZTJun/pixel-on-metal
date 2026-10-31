package com.pixelonmetal.backend;

import com.pixelonmetal.facade.PomDrawEngine;

/**
 * P1a 物化记录：buffer GL 名 int id → MTLBuffer handle(u64)。
 * orphan 换 handle 时由 registry.replace 先写回再释放旧记录（I-11）。
 */
public final class PomBuffer {
    private final int id;
    private final long handle;
    private final long size;
    // R10：同 PomTexture——CAS 防并发双 release
    private final java.util.concurrent.atomic.AtomicBoolean released =
            new java.util.concurrent.atomic.AtomicBoolean();

    public PomBuffer(int id, long handle, long size) {
        this.id = id;
        this.handle = handle;
        this.size = size;
    }

    public int id() { return id; }
    public long handle() { return handle; }
    public long size() { return size; }
    public boolean released() { return released.get(); }

    /** 延迟释放（I-10 环）：released 标记即生效挡 pending 解析，native 柄 4 commit 后真放。 */
    public void release() {
        if (released.compareAndSet(false, true) && handle != 0)
            PomDrawEngine.deferRelease(handle);
    }
}
