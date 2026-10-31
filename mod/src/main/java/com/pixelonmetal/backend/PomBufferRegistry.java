package com.pixelonmetal.backend;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P1a buffer 句柄表：id → PomBuffer。与 PomTextureRegistry 同构——
 * GL 名 id 经 register/replace 登记，allocate 负 id 留给内部自管 buffer。
 */
public final class PomBufferRegistry {
    private final AtomicInteger nextInternal = new AtomicInteger(-1);
    private final ConcurrentHashMap<Integer, PomBuffer> table = new ConcurrentHashMap<>();

    /** 内部完整记录分配（handle 已建）；返负 id。 */
    public int allocate(long handle, long size) {
        int id = nextInternal.getAndDecrement();
        table.put(id, new PomBuffer(id, handle, size));
        return id;
    }

    /** GL 名 id 登记新记录（首建路径；顶替旧记录请走 replace）。 */
    public void register(PomBuffer buf) {
        table.put(buf.id(), buf);
    }

    /**
     * I-11 orphan 回写规则：先 put 新记录再 release 旧记录——
     * boundBuf[slot]→id→record 解析在换 handle 瞬间始终命中新句柄，防悬空绑定。
     * T2：compute 化（同 PomTextureRegistry）——换入+释旧单原子步。
     */
    public void replace(PomBuffer buf) {
        table.compute(buf.id(), (k, old) -> {
            if (old != null) old.release();
            return buf;
        });
    }

    public PomBuffer get(int id) {
        return table.get(id);
    }

    /** 移除并 pomRelease 其 handle（id 不存在时静默）。 */
    public int size() { return table.size(); }

    /** 归因探针：在册 buffer 名义字节和。 */
    public long totalBytes() {
        long s = 0; for (PomBuffer b : table.values()) s += b.size(); return s;
    }

    public void release(int id) {
        table.computeIfPresent(id, (k, b) -> { b.release(); return null; });
    }
}
