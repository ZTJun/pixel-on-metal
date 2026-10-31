package com.pixelonmetal.backend;

import com.pixelonmetal.facade.PomDrawEngine;

/**
 * P1a 物化记录：纹理 GL 名 int id → MTLTexture handle(u64)。
 * fmt = MTLPixelFormat raw；released 防重复释放（release 幂等）。
 */
public final class PomTexture {
    private final int id;
    private final long handle;
    private final int width, height, format, mipLevels;
    // R10：CAS 防并发双 release（check-then-set 下两线程可同过 !released → 双 deferRelease）
    private final java.util.concurrent.atomic.AtomicBoolean released =
            new java.util.concurrent.atomic.AtomicBoolean();

    public PomTexture(int id, long handle, int width, int height,
                      int format, int mipLevels) {
        this.id = id;
        this.handle = handle;
        this.width = width;
        this.height = height;
        this.format = format;
        this.mipLevels = mipLevels;
    }

    public int id() { return id; }
    public long handle() { return handle; }
    public int width() { return width; }
    public int height() { return height; }
    public int format() { return format; }
    public int mipLevels() { return mipLevels; }
    public boolean released() { return released.get(); }

    /** 延迟释放（I-10 环）：P1c 排程落地——native 柄 4 commit 后真放。 */
    public void release() {
        if (released.compareAndSet(false, true) && handle != 0)
            PomDrawEngine.deferRelease(handle);
    }
}
