package com.pixelonmetal.backend;

import java.util.Arrays;

/**
 * GL VAO 的 Java 侧影子（SPI_MAP B3：VAO→MTLVertexDescriptor 快照 + buffer 绑定表）。
 *
 * GL 语义映射（§E2a 定稿）：
 * - attrib 槽位 i = GL attrib index（VertexFormat 元素序位，= MSL [[attribute(i)]]）；
 * - attrib.offset = GL pointer 实参（交错顶点内字节偏移）；
 * - bufferIndex = (bufId,stride) 组槽位——GL 允许同 buffer 不同 stride，
 *   Metal layout.stride per-bufferIndex，故按组拆分（vanilla 恒单组 0）；
 * - layouts 每项 {bufferIndex, stride, stepRate=0(perVertex)}；
 * - indexBufId = ELEMENT_ARRAY 绑定（随 VAO 走；VAO0 亦存）。
 */
public final class PomVertexArray {
    /** Swift pomVtxDescCreate 上限：attribCount/layoutCount ≤ 31。 */
    public static final int MAX_ATTRIBS = 31;

    /** 单 attrib 影子记录；set=false 表示 pointer 未定义（GL 初态）。 */
    public static final class Attrib {
        public int size = 4;
        public int glType = 5126;      // FLOAT
        public int stride = 0;
        public long offset = 0;
        public int bufId = 0;          // pointer 调用时刻的 ARRAY_BUFFER 绑定快照
        public boolean normalized;
        public boolean integer;        // _vertexAttribIPointer 路径
        public boolean set;            // pointer 已定义
        public boolean enabled;
    }

    /** 物化结果：attribs/layouts 直喂 pomVtxDescCreate；buffers=槽位→GL bufId（bind 用）。 */
    public static final class Desc {
        public final int[] attribs;    // [fmt,offset,bufferIndex]×MAX_ATTRIBS（fmt=0 占位）
        public final int[] layouts;    // [bufferIndex,stride,stepRate]×组数
        public final int[] buffers;    // 槽位 g → bufId
        public final long fingerprint; // attribs+layouts 内容指纹（vtxDesc 缓存 key 一员）
        /** fmt 映射失败的 enabled attrib 数（>0 → draw 应 warn-skip）。 */
        public int badFmt;

        Desc(int[] attribs, int[] layouts, int[] buffers, long fingerprint) {
            this.attribs = attribs;
            this.layouts = layouts;
            this.buffers = buffers;
            this.fingerprint = fingerprint;
        }
    }

    private final int id;
    private final Attrib[] attribs = new Attrib[MAX_ATTRIBS];
    private int indexBufId;

    public PomVertexArray(int id) {
        this.id = id;
        for (int i = 0; i < MAX_ATTRIBS; i++) attribs[i] = new Attrib();
    }

    public int id() { return id; }
    public int indexBuf() { return indexBufId; }
    public void indexBuf(int bufId) { indexBufId = bufId; }
    public Attrib attrib(int index) { return attribs[index]; }

    public void attribPointer(int index, int size, int glType, boolean normalized,
                              int stride, long ptr, int bufId) {
        if (index < 0 || index >= MAX_ATTRIBS) return;
        Attrib a = attribs[index];
        a.size = size;
        a.glType = glType;
        a.normalized = normalized;
        a.integer = false;
        a.stride = stride;
        a.offset = ptr;
        a.bufId = bufId;
        a.set = true;
    }

    public void attribIPointer(int index, int size, int glType, int stride,
                               long ptr, int bufId) {
        attribPointer(index, size, glType, false, stride, ptr, bufId);
        attribs[index].integer = true;
    }

    public void enableAttrib(int index, boolean on) {
        if (index >= 0 && index < MAX_ATTRIBS) attribs[index].enabled = on;
    }

    /**
     * 构建 MTLVertexDescriptor 物化参数。
     * enabled && set 的 attrib 进 attribs[]；fmt 映射失败（未知组合）→ 该槽置 0
     * 并计入 badFmt（调用方决定 warn-skip）；无任何 enabled attrib 也合法（空 desc）。
     * @return Desc；badFmt>0 时调用方应 warn-skip 本次 draw
     */
    public Desc buildDesc() {
        com.pixelonmetal.diag.PomHot.hit("vaoDesc"); // 每 draw 4×int[] 分配——churn 嫌疑
        int[] attrs = new int[MAX_ATTRIBS * 3];
        int[] layouts = new int[MAX_ATTRIBS * 3];
        int[] buffers = new int[MAX_ATTRIBS];
        int[] groupOf = new int[MAX_ATTRIBS]; // attrib 槽 → bufferIndex
        int[] groupBuf = new int[MAX_ATTRIBS];
        int[] groupStride = new int[MAX_ATTRIBS];
        int groups = 0;
        int badFmt = 0;
        for (int i = 0; i < MAX_ATTRIBS; i++) {
            Attrib a = attribs[i];
            if (!a.enabled || !a.set) continue;
            int fmt = PomMtl.vertexFormat(a.glType, a.size, a.normalized, a.integer);
            if (fmt == PomMtl.VTX_INVALID) { badFmt++; continue; }
            // R8：GL stride=0 = 紧密排布（size*typeSize）；Metal perVertex
            // stride=0 是"常量取数"语义相反——下发前归一为有效步长。
            int effStride = a.stride != 0 ? a.stride : a.size * glTypeSize(a.glType);
            int g = findGroup(groupBuf, groupStride, groups, a.bufId, effStride);
            if (g < 0) {
                if (groups >= MAX_ATTRIBS) { badFmt++; continue; }
                g = groups;
                groupBuf[g] = a.bufId;
                groupStride[g] = effStride;
                groups++;
            }
            groupOf[i] = g;
            attrs[i * 3] = fmt;
            attrs[i * 3 + 1] = (int) a.offset;
            attrs[i * 3 + 2] = g;
        }
        for (int g = 0; g < groups; g++) {
            layouts[g * 3] = g;
            layouts[g * 3 + 1] = groupStride[g];
            layouts[g * 3 + 2] = 0; // perVertex
            buffers[g] = groupBuf[g];
        }
        Desc d = new Desc(attrs, Arrays.copyOf(layouts, groups * 3),
                Arrays.copyOf(buffers, groups), fingerprint(attrs, layouts, groups));
        d.badFmt = badFmt;
        return d;
    }

    /** GL 类型字节宽（5120-5126）；未知类型按 4 兜底（与 FLOAT/INT 同宽防低估）。 */
    private static int glTypeSize(int glType) {
        return switch (glType) {
            case 5120, 5121 -> 1;
            case 5122, 5123 -> 2;
            default -> 4;
        };
    }

    private int findGroup(int[] groupBuf, int[] groupStride, int groups, int bufId, int stride) {
        for (int g = 0; g < groups; g++) {
            if (groupBuf[g] == bufId && groupStride[g] == stride) return g;
        }
        return -1;
    }

    /** attribs（全槽）+layouts（有效组）的内容指纹（FNV-1a 64bit）。 */
    private static long fingerprint(int[] attrs, int[] layouts, int groups) {
        long h = 0xcbf29ce484222325L;
        for (int v : attrs) {
            h = (h ^ v) * 0x100000001b3L;
        }
        for (int g = 0; g < groups * 3; g++) {
            h = (h ^ layouts[g]) * 0x100000001b3L;
        }
        return h;
    }
}
