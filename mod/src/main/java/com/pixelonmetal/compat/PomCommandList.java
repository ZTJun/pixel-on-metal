package com.pixelonmetal.compat;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.facade.PomDrawEngine;
import com.pixelonmetal.facade.PomFacade;
import com.pixelonmetal.facade.PomStats;
import me.jellysquid.mods.sodium.client.gl.array.GlVertexArray;
import me.jellysquid.mods.sodium.client.gl.buffer.*;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.gl.device.DrawCommandList;
import me.jellysquid.mods.sodium.client.gl.sync.GlFence;
import me.jellysquid.mods.sodium.client.gl.tessellation.GlPrimitiveType;
import me.jellysquid.mods.sodium.client.gl.tessellation.GlTessellation;
import me.jellysquid.mods.sodium.client.gl.tessellation.TessellationBinding;
import me.jellysquid.mods.sodium.client.gl.util.EnumBitField;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * P2/m2：CommandList 替身——Embeddium 设备层 18 操作落 PomBridge 语义。
 *
 * 对象模型：GlBuffer/GlVertexArray 构造器由 mixin 中和（glGen*→伪 id），
 * 真实 native 资源经 PomGl 注册表间接物化；一切 native 调用先查
 * PomGl.ready()，桥未就绪时计数跳过（不 crash）。
 *
 * 时序：本类方法直接编码进当前帧 cb（ensureCommandBuffer）——与 facade
 * 单 cb/帧模型一致；map/unmap 走 CPU 侧 ByteBuffer 假象 + unmap 写回。
 */
public final class PomCommandList implements CommandList {

    // ---- 资源创建 ----

    @Override
    public GlMutableBuffer createMutableBuffer() {
        PomStats.hit("compat.bufNew");
        return new GlMutableBuffer();      // ctor 内 glGenBuffers 由 mixin 中和→伪 id
    }

    @Override
    public GlImmutableBuffer createImmutableBuffer(long bufferSize,
                                                   EnumBitField<GlBufferStorageFlags> flags) {
        PomStats.hit("compat.bufNew");
        return new GlImmutableBuffer(flags);
    }

    @Override
    public GlTessellation createTessellation(GlPrimitiveType primitiveType,
                                             TessellationBinding[] bindings) {
        PomStats.hit("compat.tessNew");
        return new PomGlTessellation(primitiveType, bindings);
    }

    @Override
    public GlFence createFence() {
        PomStats.hit("compat.fenceNew");
        return new PomGlFence();
    }

    // ---- 存储与上传 ----

    @Override
    public void allocateStorage(GlMutableBuffer buffer, long bufferSize, GlBufferUsage usage) {
        buffer.setSize(bufferSize);
        if (!ready() || !PomGl.ready()) return;
        PomGl.bufferHandle(buffer.handle(), bufferSize);   // 物化/扩容（幂等）
    }

    @Override
    public void uploadData(GlMutableBuffer glBuffer, ByteBuffer byteBuffer, GlBufferUsage usage) {
        long size = byteBuffer.remaining();
        if (!ready() || !PomGl.ready()) { PomStats.hit("compat.uploadSkip"); return; }
        long nh = PomGl.bufferHandle(glBuffer.handle(), Math.max(size, glBuffer.getSize()));
        if (nh == 0) return;
        glBuffer.setSize(Math.max(size, glBuffer.getSize()));
        long src = MemoryUtil.memAddress(byteBuffer);
        // P2-I9 竞态修复：不再 pomBufUpload contents() 直写（对在飞 cb GPU 读无序——
        // 水面条纹/破坏半屏闪根因）；走 UPLOADS 队列，同帧 cb 内 staging→blit 保序。
        PomFacade.UPLOADS.enqueueBufHandle(nh, glBuffer.getSize(), 0, src, size);
        PomStats.hit("compat.upload");
    }

    @Override
    public void copyBufferSubData(GlBuffer src, GlBuffer dst,
                                  long readOffset, long writeOffset, long bytes) {
        if (!ready() || !PomGl.ready()) { PomStats.hit("compat.copySkip"); return; }
        long dstH = PomGl.bufferHandle(dst.handle(), writeOffset + bytes);
        if (dstH == 0) { PomStats.hit("compat.copySkip"); return; }
        long srcH = PomGl.lookup(src.handle());
        if (srcH == 0) { PomStats.hit("compat.copySkip"); return; }
        // P2-I9：GPU BufToBuf 也入队——uploadData 的 blit 已按序排在它前面，
        // 旧 immediate-blit 会在排队上传落盘前读 staging（同族乱序）。
        // pendingStaging 折叠机制退役：队列自持拷贝使"此刻内容"语义天然成立。
        PomFacade.UPLOADS.enqueueBufCopy(srcH, readOffset, dstH,
                writeOffset + bytes, writeOffset, bytes);
        PomStats.hit("compat.copy");
        if (!copyProbeMarked) {
            copyProbeMarked = true;
            long sp = PomBridge.pomBufContents(srcH);
            StringBuilder sd = new StringBuilder();
            if (sp != 0) for (int i = 0; i < 8; i++) {
                sd.append(MemoryUtil.memGetInt(sp + readOffset + i * 4L)).append(',');
            }
            com.pixelonmetal.diag.PomState.markKV("COPY_FIRST",
                    "srcH=" + srcH + " dstH=" + dstH + " ro=" + readOffset
                    + " wo=" + writeOffset + " n=" + bytes + " src{" + sd + "}");
        }
    }

    private static boolean copyProbeMarked = false;

    // ---- 映射 ----

    @Override
    public GlBufferMapping mapBuffer(GlBuffer buffer, long offset, long length,
                                     EnumBitField<GlBufferMapFlags> flags) {
        if (length > Integer.MAX_VALUE) { PomStats.hit("compat.mapOversize"); return null; }
        PomGlBufferMapping m = new PomGlBufferMapping(buffer, offset, (int) length);
        buffer.setActiveMapping(m);
        PomStats.hit("compat.map");
        return m;
    }

    @Override
    public void unmap(GlBufferMapping map) {
        if (map instanceof PomGlBufferMapping m) {
            m.flushToDevice();
            m.dispose();
        }
        map.getBufferObject().setActiveMapping(null);
        PomStats.hit("compat.unmap");
    }

    @Override
    public void flushMappedRange(GlBufferMapping map, int offset, int length) {
        // P2/m3 修复：此前只计数——staging/mapped 路径的 GPU 侧永远拿不到数据。
        // offset/length 相对映射区起始（GL 语义）；fake 缓冲对应 [mapOffset, +len)。
        PomStats.hit("compat.mapFlush");
        if (!(map instanceof PomGlBufferMapping m) || !PomGl.ready() || length <= 0) return;
        long nh = PomGl.lookup(map.getBufferObject().handle());
        if (nh == 0) { PomStats.hit("compat.mapFlushSkip"); return; }
        java.nio.ByteBuffer mb = map.getMemoryBuffer();
        long src = MemoryUtil.memAddress(mb) + offset;
        // P2-I9：映射写回同样入队保序（不直写存活柄）
        PomFacade.UPLOADS.enqueueBufHandle(nh, m.mapOffset() + m.mapLength(),
                m.mapOffset() + offset, src, length);
    }

    // ---- 绑定与删除 ----

    @Override
    public void bindVertexArray(GlVertexArray array) { PomStats.hit("compat.vaoBind"); }

    @Override
    public void unbindVertexArray() { PomStats.hit("compat.vaoUnbind"); }

    @Override
    public void bindBuffer(GlBufferTarget target, GlBuffer buffer) {
        PomStats.hit("compat.bufBind");
    }

    @Override
    public void deleteBuffer(GlBuffer buffer) {
        if (PomGl.ready()) {
            int id;
            try { id = buffer.handle(); } catch (IllegalStateException e) { id = 0; }
            if (id != 0) { PomGl.release(id); }
        }
        buffer.invalidateHandle();
        PomStats.hit("compat.bufDel");
    }

    @Override
    public void deleteVertexArray(GlVertexArray vertexArray) {
        vertexArray.invalidateHandle();
        PomStats.hit("compat.vaoDel");
    }

    @Override
    public void deleteTessellation(GlTessellation tessellation) {
        if (tessellation instanceof PomGlTessellation t) t.delete(this);
    }

    // ---- 绘制入口 ----

    @Override
    public DrawCommandList beginTessellating(GlTessellation tessellation) {
        PomStats.hit("compat.beginTess");
        return new PomDrawCommandList(
                tessellation instanceof PomGlTessellation t ? t : null);
    }

    // ---- 生命周期 ----

    @Override
    public void flush() { PomStats.hit("compat.flush"); }

    @Override
    public void close() { flush(); }

    private static boolean ready() {
        return PomGl.ready();
    }
}
