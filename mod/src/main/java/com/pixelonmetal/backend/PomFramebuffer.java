package com.pixelonmetal.backend;

import java.util.Arrays;

/**
 * FBO 对象（SPI_MAP B4/B11）：无 native 对象，纯句柄表+附件表。
 * P1a：附件字段写入 **PomTexture id**（int 语义；long 槽位沿旧签名保测试兼容），
 * handle 由 PomTextureRegistry 二次解析；tex 值=0 表示无附件。
 * id=0 特判：常驻 screenTex 语义载体（R5——registry 构造时 seed 预占，
 * 附件表由 PomPresentLoop 回填；draw 下发留 P1c）。
 * pass descriptor 由 draw 侧按本表物化。
 */
public final class PomFramebuffer {
    private static final int MAX_COLOR_ATTACHMENTS = 8;

    private final int id;
    // 附件槽打包：低32=tex id，bits32-39=level，bits40-47=slice（G4 mip/层附件）
    private final long[] colorTex = new long[MAX_COLOR_ATTACHMENTS];
    private long depthTex;
    private long stencilTex;
    private int width, height;

    PomFramebuffer(int id) {
        this.id = id;
    }

    private static long pack(long tex, int level, int slice) {
        return (tex & 0xFFFFFFFFL) | ((level & 0xFFL) << 32) | ((slice & 0xFFL) << 40);
    }

    public int id() { return id; }

    // tex 参数 = PomTexture id（非 native handle）
    public void setColor(int index, long tex) { setColor(index, tex, 0, 0); }
    public void setColor(int index, long tex, int level, int slice) {
        colorTex[index] = pack(tex, level, slice);
    }
    public void setDepth(long tex) { setDepth(tex, 0, 0); }
    public void setDepth(long tex, int level, int slice) { depthTex = pack(tex, level, slice); }
    public void setStencil(long tex) { setStencil(tex, 0, 0); }
    public void setStencil(long tex, int level, int slice) { stencilTex = pack(tex, level, slice); }
    public void setSize(int w, int h) { width = w; height = h; }

    public long colorTex(int index) { return colorTex[index] & 0xFFFFFFFFL; }
    public int colorLevel(int index) { return (int) (colorTex[index] >> 32 & 0xFF); }
    public int colorSlice(int index) { return (int) (colorTex[index] >> 40 & 0xFF); }
    public long depthTex() { return depthTex & 0xFFFFFFFFL; }
    public int depthLevel() { return (int) (depthTex >> 32 & 0xFF); }
    public int depthSlice() { return (int) (depthTex >> 40 & 0xFF); }
    public long stencilTex() { return stencilTex & 0xFFFFFFFFL; }
    public int stencilLevel() { return (int) (stencilTex >> 32 & 0xFF); }
    public int stencilSlice() { return (int) (stencilTex >> 40 & 0xFF); }
    public int width() { return width; }
    public int height() { return height; }

    public void clearAttachments() {
        Arrays.fill(colorTex, 0L);
        depthTex = 0L;
        stencilTex = 0L;
    }
}
