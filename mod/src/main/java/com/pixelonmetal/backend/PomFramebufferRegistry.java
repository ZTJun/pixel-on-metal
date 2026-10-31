package com.pixelonmetal.backend;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * FBO id 分配器（GL 语义：glGenFramebuffers 返新名不复用；
 * SPI_MAP B4 review B-1 补漏项）。id 0 保留给默认帧缓冲（屏幕）。
 * R5/B5：ctor 内 seed 预占 id 0 = 常驻 screenTex 语义载体，
 * 附件表由 PomPresentLoop 按 drawable 尺寸回填。
 */
public final class PomFramebufferRegistry {
    // I-5：与 PomFacade 同款命名空间隔离——外来低位 fbo id 的 delete
    // 不得误杀 facade FBO 记录（0=默认帧缓冲仍保留）。
    private final AtomicInteger next = new AtomicInteger(0x46000000);
    private final ConcurrentHashMap<Integer, PomFramebuffer> table = new ConcurrentHashMap<>();

    public PomFramebufferRegistry() {
        // FBO0 seed：lookup(0) 恒非 null，drawFbo=0 不再走「无 drawFbo」分支
        table.put(0, new PomFramebuffer(0));
    }

    public int allocate() {
        int id = next.getAndIncrement();
        table.put(id, new PomFramebuffer(id));
        return id;
    }

    public PomFramebuffer lookup(int id) {
        return table.get(id);
    }

    public void free(int id) {
        if (id == 0) return; // FBO0 seed 不可删（glDeleteFramebuffers(0) 语义=忽略）
        table.remove(id);
    }
}
