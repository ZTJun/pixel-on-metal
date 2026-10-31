package com.pixelonmetal.compat;

import com.pixelonmetal.bridge.PomBridge;
import me.jellysquid.mods.sodium.client.gl.buffer.GlBuffer;
import me.jellysquid.mods.sodium.client.gl.buffer.GlBufferMapping;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * P2/m2：映射替身——分配 direct ByteBuffer 作 CPU 侧映射假象，
 * unmap 时整段写回 native buffer（保守：不做 sub-range 追踪，
 * flushMappedRange 仅计数；staging/partial 升级留给 m4 staging 池）。
 */
public final class PomGlBufferMapping extends GlBufferMapping {
    private final long mapOffset;    // 映射区在 buffer 内的起始偏移
    private final int mapLength;

    public PomGlBufferMapping(GlBuffer buffer, long mapOffset, int mapLength) {
        // 字节序契约：LWJGL glMapBuffer* 返 nativeOrder 缓冲——Embeddium 经
        // asIntBuffer().put 写索引依赖此序；allocateDirect 默认 BIG_ENDIAN 会把
        // 索引数据按 BE 写进 Metal buffer（实测 ib 内容 <<24）。必须显式 native。
        super(buffer, ByteBuffer.allocateDirect(Math.max(1, mapLength))
                .order(java.nio.ByteOrder.nativeOrder()));
        this.mapOffset = mapOffset;
        this.mapLength = mapLength;
    }

    @Override
    public void dispose() { super.dispose(); }

    public long mapOffset() { return mapOffset; }
    public int mapLength() { return mapLength; }

    /** unmap 写回：映射区内容 → native buffer（size 取自映射范围）。
     *  P2-I9：走 UPLOADS 保序——直写存活柄对在飞 cb GPU 读无序。 */
    public void flushToDevice() {
        long nh = PomGl.lookup(getBufferObject().handle());
        if (nh == 0 || !PomGl.ready()) return;
        ByteBuffer map = getMemoryBuffer();
        map.clear();
        com.pixelonmetal.facade.PomFacade.UPLOADS.enqueueBufHandle(nh,
                mapOffset + mapLength, mapOffset,
                MemoryUtil.memAddress(map), mapLength);
    }
}
