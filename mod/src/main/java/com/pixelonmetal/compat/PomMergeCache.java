package com.pixelonmetal.compat;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.diag.PomHot;
import com.pixelonmetal.facade.PomDrawEngine;
import com.pixelonmetal.facade.PomFacade;
import com.pixelonmetal.facade.PomStats;
import org.lwjgl.system.MemoryUtil;

/**
 * L2v2 (region,pass) 合并索引缓存：把 MultiDrawBatch 的 (elemOff,count,
 * baseVertex) 三元组序列烘焙为一条连续 u32 索引流（baseVertex 烘进索引
 * 值本身）→ 每批恒定 1 条普通 drawIndexedPrimitives（baseVertex=0），
 * 替代 BVN 的 N 条逐命令编码。API 面普查的唯一 per-draw 编码归零路
 * （Metal 无 multi-draw；ICB 因 fragment 直绑纹理结构性不适用，§9.3）。
 *
 * 判净键 = (tess 身份, progId) + {参数 hash, batchSize, iboH, iboGen,
 * vboH, vboSize, prim, srcIdxType, vStride}。与 ICB 键同族，差异项：
 *  - iboGen：合并缓冲是**拷贝**——同柄 ibo 被 UPLOADS 同帧 blit 改写时
 *    参数/句柄全不变，须同柄写代际区分（ICB 回放读活 ibo 天然免疫）。
 *  - vbo 内容改动不影响已烘索引（顶点仍活读）→ vboH/vboSize 仅护
 *    baseV 对界语义，不入内容代际。
 *
 * 正确性主轴（CPU 烘焙 vs GPU 时间线写序）：
 *  - pending 写未落 ibo：base contents 陈旧 → 烘焙源按命令解算为
 *    「pending src 拷本（UPLOADS.pendingSrc）优先，无覆盖读 base」——
 *    覆盖语义与 GPU 同帧 blit 后的 ibo 逐字节等价；部分/复合覆盖不可
 *    简单解算 → 本帧回退 BVN（entry 不更新，下帧重试）。
 *  - 已 flush 未完成的写：base 对未覆盖区恒真，对写过区要等其 cb 落地
 *    （UPLOADS.landSeq + PomDrawEngine.completedSeq），未落地 → 回退。
 *  - dst 重建必换新柄（旧柄 deferRelease）：重写被在飞 cb 引用的旧
 *    dst 是 P2-I9 同族竞态；alloc 成本换简单正确（量级见遥测再优化）。
 *
 * 等价性：triangle-list 下纯拼接不改图元边界（三元组对齐天然成立，
 * count%3≠0 属源数据问题，BVN 同样原样发）。skipped 口径与 BVN 一致。
 */
public final class PomMergeCache {

    // 默认 ON（31246a1-dirty 实跑：draw/batch≈1.01、FT p50=8.4ms、cbE=0）；
    // 急停：-Dpom.merge=0/false/no。
    private static final boolean ON = truthy();
    private static boolean truthy() {
        String v = System.getProperty("pom.merge");
        return !("0".equals(v) || "false".equalsIgnoreCase(v)
                || "no".equalsIgnoreCase(v));
    }

    /** dst 槽环深度：与 staging ring/deferRelease 同一安全性论证——
     *  在飞 cb ≤ MAX_INFLIGHT(3) < 4，重写前查「上次引用本槽的 cb
     *  是否已落地」（dstUse ≤ completedSeq），已落地即 CPU 重写安全；
     *  全槽在飞则抢最旧槽+deferRelease（挂起释放兜住在飞引用）。 */
    private static final int DST_RING = 4;

    private static final class Entry {
        long hash; int batchSize;
        long iboH, iboGen, vboH, vboSize;
        int prim, srcIdxType, vStride;
        long worldGen, viewGen;                    // L3b 代际签名（烘焙时快照）
        final long[] dstH = new long[DST_RING];    // 合并 u32 索引柄（本条目唯一所有）
        final long[] dstCap = new long[DST_RING];  // 各槽已分配容量（字节）
        final long[] dstUse = new long[DST_RING];  // 上次被 draw 引用的 cb 序号（0=从未）
        int dstIdx = -1;                           // 当前内容所在槽
        long total; int skipped;                   // 烘焙结果：u32 索引数 + 跳过命令数
    }

    private static final class Key {
        final Object tess; final int prog;
        Key(Object t, int p) { tess = t; prog = p; }
        @Override public boolean equals(Object o) {
            return o instanceof Key k && k.tess == tess && k.prog == prog;
        }
        @Override public int hashCode() {
            return System.identityHashCode(tess) * 31 + prog;
        }
    }

    private static final java.util.HashMap<Key, Entry> CACHE = new java.util.HashMap<>();
    private static long[] srcPtrs = new long[256];       // 逐命令有效源地址
    private static long[] spans = new long[3 * 64];      // pending 写覆盖表（64 项封顶）
    private static java.nio.ByteBuffer srcBuf =          // srcPtrs 的 direct 承载
            java.nio.ByteBuffer.allocateDirect(256 * 8)
                    .order(java.nio.ByteOrder.nativeOrder());

    /**
     * drawChunkBatch 内 UPLOADS.flush 之前调用（pending 覆盖视图只在 flush 前
     * 完整可见）。烘焙在 render 线程同步完成。
     * @return {dstH, total, skipped} 可直接 pomRpeDrawIndexed；null=回退 BVN。
     */
    public static long[] prepare(Object tess, int progId, int prim, int srcIdxType,
            int vStride, long iboH, long iboSize, long vboH, long vboSize,
            long pElemPtr, long pElemCount, long pBaseVertex, int n) {
        if (!ON || tess == null || n <= 0) return null;
        long gen = PomFacade.UPLOADS.genOf(iboH);
        Key k = new Key(tess, progId);
        Entry e = CACHE.get(k);
        long h = 0; boolean hasH = false;
        if (e != null && e.batchSize == n && e.iboH == iboH
                && e.iboGen == gen && e.vboH == vboH && e.vboSize == vboSize
                && e.prim == prim && e.srcIdxType == srcIdxType
                && e.vStride == vStride && e.dstIdx >= 0) {
            // L3b：genPair 全同 ⇒ 批字节逐字节不变（证明档 l3-generation-key.md）——
            // 跳过 3×n 内容哈希；gen 失配回退原哈希判净（同成本无损）。
            // 比较与快照都用「遍历代际」snap 对（审计 BUG-B：帧内 traversal
            // 后 bump 的 gen 会被错开）；hash 判净命中须回写快照重新武装
            // （审计 BUG-A：不回写则移动一次后快径永久失效）。
            if (PomL3.ON && e.worldGen == PomL3.snapWorld && e.viewGen == PomL3.snapView) {
                PomStats.hit("merge.cleanGen"); PomHot.hit("mrgGen");
                e.dstUse[e.dstIdx] = PomDrawEngine.commitSeqNext();
                return new long[]{e.dstH[e.dstIdx], e.total, e.skipped};
            }
            h = hash(pElemPtr, pElemCount, pBaseVertex, n); hasH = true;
            if (e.hash == h) {
                PomStats.hit("merge.clean");
                e.worldGen = PomL3.snapWorld; e.viewGen = PomL3.snapView;
                e.dstUse[e.dstIdx] = PomDrawEngine.commitSeqNext(); // 本帧 draw 将引用
                return new long[]{e.dstH[e.dstIdx], e.total, e.skipped};
            }
        }
        if (!hasH) h = hash(pElemPtr, pElemCount, pBaseVertex, n);
        PomStats.hit("merge.dirty");

        // ---- 逐命令有效源解算 + 总索引数（pending 覆盖优先，base 次之）----
        if (srcPtrs.length < n) {
            srcPtrs = new long[Math.max(n, srcPtrs.length * 2)];
            srcBuf = java.nio.ByteBuffer.allocateDirect(srcPtrs.length * 8)
                    .order(java.nio.ByteOrder.nativeOrder());
        }
        int nSpans = PomFacade.UPLOADS.pendingSpans(iboH, spans);
        if (nSpans < 0) { PomStats.hit("merge.complex"); return null; }
        int elemSize = srcIdxType == 0 ? 2 : 4;
        long basePtr = 0;
        boolean usesBase = false;
        long totalMax = 0;
        for (int i = 0; i < n; i++) {
            long elemOff = MemoryUtil.memGetLong(pElemPtr + i * 8L);
            int count = MemoryUtil.memGetInt(pElemCount + i * 4L);
            int baseV = MemoryUtil.memGetInt(pBaseVertex + i * 4L);
            long ptr = 0;
            if (count > 0 && elemOff >= 0
                    && elemOff + (long) count * elemSize <= iboSize
                    && baseV >= 0 && (long) baseV * vStride < vboSize) {
                long end = elemOff + (long) count * elemSize;
                long sp = 0; boolean partial = false;
                for (int s = 0; s < nSpans; s++) {
                    long sOff = spans[s * 3], sEnd = sOff + spans[s * 3 + 2];
                    if (elemOff >= sOff && end <= sEnd) {
                        sp = spans[s * 3 + 1] + (elemOff - sOff);   // 后写覆盖先写
                    } else if (elemOff < sEnd && end > sOff) {
                        partial = true;
                    }
                }
                if (partial) { PomStats.hit("merge.complex"); return null; }
                if (sp != 0) {
                    ptr = sp;
                } else {
                    usesBase = true;
                    if (basePtr == 0) basePtr = PomBridge.pomBufContents(iboH);
                    if (basePtr == 0) { PomStats.hit("merge.noBase"); return null; }
                    ptr = basePtr + elemOff;
                }
                totalMax += count;
            }
            srcPtrs[i] = ptr;
        }
        // 事件缺席（inflightEvt==0 降级态）completedSeq() 返 MAX_VALUE，
        // 一切「已落地」判定恒真——环复用与 base 读都会失去安全前提
        // （I-9 同族竞态）。视同零落地：未用槽可首配、已用槽全不合格
        // 落 deferRelease+新柄兜底 = 环前旧行为；base 读恒判未落地。
        long completed = PomDrawEngine.inflightEvent() != 0
                ? PomDrawEngine.completedSeq() : 0L;
        // base 读要求该柄全部已编码写已落地（flush 后 cb 仍在飞的窗口内
        // base contents 对写过区是陈旧值——烘进合并缓冲会沉淀为持久错误）
        if (usesBase) {
            long land = PomFacade.UPLOADS.landSeqOf(iboH);
            if (land > completed) {
                PomStats.hit("merge.unlanded");
                return null;
            }
        }

        // ---- dst 槽环：优先重写「上次引用已落地」的已有柄（省分配）；
        //  安全槽但柄不够大→退役换新；全槽在飞→抢最旧槽（deferRelease
        //  兜住在飞引用）。重写被在飞 cb 读的柄是 P2-I9 同族竞态。 ----
        long need = Math.max(4, totalMax * 4);
        if (e == null) { e = new Entry(); CACHE.put(k, e); }
        int s = -1;
        for (int t = 1; t <= DST_RING; t++) {
            int c = Math.floorMod(e.dstIdx + t, DST_RING);
            if (e.dstUse[c] <= completed) { s = c; if (e.dstH[c] != 0 && e.dstCap[c] >= need) break; }
        }
        if (s < 0) s = Math.floorMod(e.dstIdx + 1, DST_RING);
        long nh;
        if (e.dstH[s] != 0 && e.dstCap[s] >= need && e.dstUse[s] <= completed) {
            nh = e.dstH[s];
            PomStats.hit("merge.dstReuse");
        } else {
            if (e.dstH[s] != 0) PomDrawEngine.deferRelease(e.dstH[s]);
            nh = PomBridge.pomBufCreate(PomBridge.device(), need, 0);
            if (nh == 0) { PomStats.hit("merge.allocFail"); return null; }
            PomStats.add("bufAlloc.merge", need);
            e.dstH[s] = nh; e.dstCap[s] = need;
        }
        e.dstIdx = s;
        srcBuf.asLongBuffer().clear().put(srcPtrs, 0, n);
        long r = PomBridge.pomMergeBake(nh, pElemPtr, pElemCount, pBaseVertex,
                MemoryUtil.memAddress(srcBuf), n, srcIdxType, iboSize,
                vboSize, vStride, e.dstCap[s]);
        if (r < 0) { PomStats.hit("merge.bakeFail"); PomBridge.pomRelease(nh);
            e.dstH[s] = 0; e.dstCap[s] = 0; e.dstIdx = -1; return null; }
        e.dstUse[s] = PomDrawEngine.commitSeqNext();   // 本帧 draw 将引用
        e.total = r >>> 32; e.skipped = (int) (r & 0xFFFFFFFFL);
        e.hash = h; e.batchSize = n; e.iboH = iboH; e.iboGen = gen;
        e.vboH = vboH; e.vboSize = vboSize; e.prim = prim;
        e.srcIdxType = srcIdxType; e.vStride = vStride;
        e.worldGen = PomL3.snapWorld; e.viewGen = PomL3.snapView; // L3b 遍历代际快照
        PomStats.add("merge.baked", e.total);
        return new long[]{e.dstH[e.dstIdx], e.total, e.skipped};
    }

    /** tess 销毁逐出（PomGlTessellation.delete 钩）——整环退役。 */
    public static void evict(Object tess) {
        if (!ON || tess == null) return;
        var it = CACHE.entrySet().iterator();
        while (it.hasNext()) {
            var en = it.next();
            if (en.getKey().tess == tess) {
                for (long h : en.getValue().dstH) {
                    if (h != 0) PomDrawEngine.deferRelease(h);
                }
                it.remove();
            }
        }
    }

    /** 三裸数组 FNV-1a 指纹（参数判净键）。 */
    private static long hash(long ep, long ec, long bv, int n) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < n; i++) {
            h = (h ^ MemoryUtil.memGetLong(ep + i * 8L)) * 0x100000001b3L;
            h = (h ^ MemoryUtil.memGetInt(ec + i * 4L)) * 0x100000001b3L;
            h = (h ^ MemoryUtil.memGetInt(bv + i * 4L)) * 0x100000001b3L;
        }
        return h;
    }
}
