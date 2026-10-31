package com.pixelonmetal.backend;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P1a 纹理句柄表：id → PomTexture。
 * 两条 id 路径：GL 名（PomFacade.genTex 计数器，≥1）经 register/replace 登记；
 * 内部资源（screenTex 等自管纹理，GL 名不可达）经 allocate 取负 id 避让碰撞。
 */
public final class PomTextureRegistry {
    private final AtomicInteger nextInternal = new AtomicInteger(-1);
    private final ConcurrentHashMap<Integer, PomTexture> table = new ConcurrentHashMap<>();

    /** 内部完整记录分配（handle 已建）；返负 id（GL 名空间恒 ≥0，不撞车）。 */
    public int allocate(long handle, int w, int h, int fmt, int mipLevels) {
        int id = nextInternal.getAndDecrement();
        table.put(id, new PomTexture(id, handle, w, h, fmt, mipLevels));
        return id;
    }

    /** GL 名 id 登记新记录（首建路径；顶替旧记录请走 replace）。 */
    public void register(PomTexture tex) {
        table.put(tex.id(), tex);
    }

    /**
     * I-11 序：先 put 新记录再 release 旧记录——
     * boundTex/fbo 附件按 id 二次解析时永不悬空。
     * T2：compute 化——换入+释旧在单个 map 原子操作内，消除并发 replace
     * 交错窗口（旧 put+release 两步间第三者 put 可插进旧记录释放之后、
     * 新记录落位之前观察到悬态）。
     */
    public void replace(PomTexture tex) {
        table.compute(tex.id(), (k, old) -> {
            if (old != null) old.release();
            return tex;
        });
    }

    public PomTexture get(int id) {
        return table.get(id);
    }

    /** 移除并 pomRelease 其 handle（id 不存在时静默）。 */
    public int size() { return table.size(); }

    /** 归因探针：在册纹理 level0 名义字节和（×4Bpp 粗估，未含 mip 增量）。 */
    public long totalBytes() {
        long s = 0; for (PomTexture t : table.values()) s += (long) t.width() * t.height() * 4; return s;
    }

    public void release(int id) {
        table.computeIfPresent(id, (k, t) -> { t.release(); return null; });
    }
}
