package com.pixelonmetal.compat;

import com.pixelonmetal.backend.PomMtl;
import com.pixelonmetal.facade.PomStats;
import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexAttributeBinding;
import me.jellysquid.mods.sodium.client.gl.buffer.GlBuffer;
import me.jellysquid.mods.sodium.client.gl.buffer.GlBufferTarget;
import me.jellysquid.mods.sodium.client.gl.tessellation.TessellationBinding;

/**
 * L3a：tess 级派生描述缓存——bindings（record 数组）与 primitiveType 均
 * 构造期 final，attribs/layouts/fp/stride/fmt/prim 是其纯函数，懒算一次
 * 终身复用（PomDrawCommandList 每批新建实例，缓存只能挂 tess 侧）。
 * 动态量不入此表：vbo/ibo 的 Metal 柄（realloc 同 GL id 换新）与 size
 * 仍逐调 PomGl.lookup/size；indexType 逐调解析。
 * ok=false=结构缺陷批（noBind/badFmt/unknownFmt/prim），命中计数在
 * 计算时一次性入账——缺陷按 tess 定性而非按调用累计。
 */
final class PomTessDesc {
    final GlBuffer vbo, ibo;
    final int[] attribs;   // 4 槽 × {fmt,pointer,0}
    final int[] layouts;   // {0,stride,0}
    final long fp;
    final int stride, fmt, prim;
    final boolean ok;

    private PomTessDesc(GlBuffer vbo, GlBuffer ibo, int[] attribs,
            int[] layouts, long fp, int stride, int fmt, int prim, boolean ok) {
        this.vbo = vbo; this.ibo = ibo; this.attribs = attribs;
        this.layouts = layouts; this.fp = fp;
        this.stride = stride; this.fmt = fmt; this.prim = prim; this.ok = ok;
    }

    static PomTessDesc of(PomGlTessellation t) {
        GlBuffer vbo = null, ibo = null;
        GlVertexAttributeBinding[] attrs = null;
        for (TessellationBinding b : t.bindings()) {
            if (b.target() == GlBufferTarget.ARRAY_BUFFER) {
                vbo = b.buffer(); attrs = b.attributeBindings();
            } else if (b.target() == GlBufferTarget.ELEMENT_BUFFER) {
                ibo = b.buffer();
            }
        }
        if (vbo == null || ibo == null || attrs == null || attrs.length == 0) {
            PomStats.hit("chunk.noBind");
            return bad(vbo, ibo);
        }
        int[] attribs = new int[4 * 3];
        int stride = 0;
        for (GlVertexAttributeBinding a : attrs) {
            int af = PomMtl.vertexFormat(a.getFormat(), a.getCount(),
                    a.isNormalized(), a.isIntType());
            int idx = a.getIndex();
            if (af == PomMtl.VTX_INVALID || idx < 0 || idx >= 4) {
                PomStats.hit("chunk.badFmt");
                return bad(vbo, ibo);
            }
            attribs[idx * 3] = af;
            attribs[idx * 3 + 1] = a.getPointer();
            attribs[idx * 3 + 2] = 0;
            stride = Math.max(stride, a.getStride());
        }
        int[] layouts = {0, stride, 0};
        int fmt = PomChunkProgram.formatOf(stride, attribs[0], attribs[9], attribs[10]);
        if (fmt == PomChunkProgram.FMT_UNKNOWN) {
            PomStats.hit("chunk.unknownFmt" + stride);
            return bad(vbo, ibo);
        }
        int prim = PomMtl.primitiveType(t.getPrimitiveType().getId());
        if (prim < 0) {
            PomStats.hit("chunk.prim");
            return bad(vbo, ibo);
        }
        return new PomTessDesc(vbo, ibo, attribs, layouts,
                fp(attribs, layouts), stride, fmt, prim, true);
    }

    private static PomTessDesc bad(GlBuffer vbo, GlBuffer ibo) {
        return new PomTessDesc(vbo, ibo, new int[12], new int[3],
                0L, 0, PomChunkProgram.FMT_UNKNOWN, -1, false);
    }

    /** attribs+layouts 的 FNV-1a 指纹（vtxDesc 缓存键——只需确定性唯一）。 */
    private static long fp(int[] attribs, int[] layouts) {
        long h = 0xcbf29ce484222325L;
        for (int v : attribs) { h = (h ^ v) * 0x100000001b3L; }
        for (int v : layouts) { h = (h ^ v) * 0x100000001b3L; }
        return h;
    }
}
