package com.pixelonmetal.compat;

import com.pixelonmetal.backend.PomMtl;
import com.pixelonmetal.facade.PomDrawEngine;
import com.pixelonmetal.facade.PomStats;
import me.jellysquid.mods.sodium.client.gl.device.DrawCommandList;
import me.jellysquid.mods.sodium.client.gl.device.MultiDrawBatch;
import me.jellysquid.mods.sodium.client.gl.tessellation.GlIndexType;

/**
 * P2/m3：DrawCommandList 物化端——MultiDrawBatch 逐命令展开为
 * drawIndexedBV（baseVertex 语义透传 Metal）。批内 pass/pipeline/vbuf/UBO
 * 单发（drawChunkBatch 内部短路）。
 *
 * tessellation 绑点即数据契约：ARRAY_BUFFER 携带属性表（槽位=MTL attribute
 * index），ELEMENT_BUFFER 为共享/区域索引缓冲；句柄经 PomGl 伪 id 反查。
 */
public final class PomDrawCommandList implements DrawCommandList {
    private final PomGlTessellation tessellation;
    private boolean closed;

    public PomDrawCommandList(PomGlTessellation tessellation) {
        this.tessellation = tessellation;
    }

    @Override
    public void multiDrawElementsBaseVertex(MultiDrawBatch batch, GlIndexType indexType) {
        com.pixelonmetal.diag.PomHot.hit("mdraw");
        if (closed || batch == null || batch.isEmpty()) return;
        // tessellation==null=异类 GlTessellation 实现（beginTessellating
        // 兜底传 null）——到不了 desc 计算面按缺陷批丢，不给 NPE。
        if (tessellation == null || tessellation.isDeleted()) {
            if (tessellation == null) PomStats.hit("chunk.noBind");
            return;
        }
        if (!PomGl.ready()) { PomStats.hit("chunk.notReady"); return; }
        int prog = PomGl.boundProgram();
        if (!PomChunkProgram.isChunkProgram(prog)) { PomStats.hit("chunk.nonProg"); return; }

        // ---- L3a：tess 级派生描述（attribs/layouts/fp/stride/fmt/prim
        //  全为 final 拓扑的纯函数，一次懒算终身复用；vbo/ibo 句柄与
        //  size 仍逐调——同 GL id 下 Metal 柄/容量可变）----
        PomTessDesc d = tessellation.desc();
        if (!d.ok || d.vbo == null || d.ibo == null) return; // 缺陷计数在 of() 已入账

        long vboH = PomGl.lookup(d.vbo.handle()), iboH = PomGl.lookup(d.ibo.handle());
        if (vboH == 0 || iboH == 0) { PomStats.hit("chunk.noHandle"); return; }

        int idxMtl = switch (indexType) {
            case UNSIGNED_INT -> PomMtl.IDX_U32;
            case UNSIGNED_SHORT -> PomMtl.IDX_U16;
            default -> -1;
        };
        if (idxMtl < 0) { PomStats.hit("chunk.idx" + indexType); return; }

        PomDrawEngine.drawChunkBatch(vboH, PomGl.size(d.vbo.handle()),
                d.attribs, d.layouts, d.fp, d.fmt, prog,
                iboH, PomGl.size(d.ibo.handle()), d.prim, idxMtl,
                batch.pElementPointer, batch.pElementCount, batch.pBaseVertex,
                batch.size(), tessellation);
    }

    @Override
    public void endTessellating() { closed = true; }

    @Override
    public void flush() { closed = true; }

    @Override
    public void close() { flush(); }
}
