package com.pixelonmetal.compat;

import com.pixelonmetal.facade.PomStats;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.gl.tessellation.GlPrimitiveType;
import me.jellysquid.mods.sodium.client.gl.tessellation.GlTessellation;
import me.jellysquid.mods.sodium.client.gl.tessellation.TessellationBinding;

/**
 * P2/m2：GlTessellation 替身——记录绑定拓扑（VBO/EBO + 属性表），
 * VAO 物化与 draw 管线在 m3 pipeline 改造期接线；当前 bind/draw 计数跳过。
 */
public final class PomGlTessellation implements GlTessellation {
    private final GlPrimitiveType primitiveType;
    private final TessellationBinding[] bindings;
    private boolean deleted;
    private volatile PomTessDesc desc;   // L3a：懒算派生描述（成员均 final 无失效面）

    public PomGlTessellation(GlPrimitiveType primitiveType, TessellationBinding[] bindings) {
        this.primitiveType = primitiveType;
        this.bindings = bindings;
    }

    @Override
    public void delete(CommandList commandList) {
        deleted = true;
        PomMergeCache.evict(this);   // L2v2：合并索引条目随 tess 生命周期
        PomStats.hit("compat.tessDel");
    }

    @Override
    public void bind(CommandList commandList) {
        PomStats.hit("compat.tessBind");   // m3：→ PomDrawEngine VAO/pipeline 物化
    }

    @Override
    public void unbind(CommandList commandList) {
        PomStats.hit("compat.tessUnbind");
    }

    @Override
    public GlPrimitiveType getPrimitiveType() { return primitiveType; }

    public TessellationBinding[] bindings() { return bindings; }
    public boolean isDeleted() { return deleted; }

    /** L3a 派生描述：幂等计算，竞态双算同值（volatile 发布可见性兜底）。 */
    PomTessDesc desc() {
        PomTessDesc d = desc;
        return d != null ? d : (desc = PomTessDesc.of(this));
    }
}
