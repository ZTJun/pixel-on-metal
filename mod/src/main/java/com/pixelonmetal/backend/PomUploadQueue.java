package com.pixelonmetal.backend;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.facade.PomDrawEngine;
import com.pixelonmetal.facade.PomFacade;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 上传保序队列（R4/B4）：上传先记 pending，帧内当前 cb 里开 blit encoder
 * 统一 flush——staging shared buf → pomBlitCopyBufToTex/BufToBuf 与在飞编码
 * 同 cb 保序（shared 资源 contents() 直写不保证对在飞 cb 的 GPU 读有序——
 * 光照图等逐帧 texSubImage 正中此竞态，故恢复 GPU blit 中转）。
 *
 * staging = RING 槽位 staging buf + offset bump。槽位按 cb（帧）推进——
 * 一帧允许多次 flush（cb 懒建 + draw 前再 flush），同帧续排同槽；
 * 槽位复用间隔 RING 帧 > 在飞深度 3，覆写安全。
 * 扩容退下的 handle 挂本槽 retired 表，下次复用同槽（越过在飞窗口）释放。
 * enqueue 时把 src 拷出自持（调用方随后可释放源内存）。
 */
public final class PomUploadQueue {
    private static final int RING = 4;  // I-f：>in-flight 深度 3，防同槽 staging 被在飞 cb 覆写
    private static final long DEFAULT_CAP = 4L << 20; // 4MB
    private static final long MAX_CAP = 64L << 20;    // 单槽上限（对齐上游 64MB ring 设计）
    private static final long FLUSH_QUOTA = 64L << 20; // 每 cb staging 配额——stitch 尖峰分帧
    private static final int SHRINK_AFTER = 240;       // 连续低水位帧数→回缩（~4s@60fps）
    private static final long ALIGN = 16L;            // 相邻 copy 的 srcOff 对齐

    private static final class PendingTex {
        final int texId, level, x, y, w, h, rowBytes;
        final ByteBuffer src; // enqueue 时已拷出（src 可能是 STB 裸指针，flush 前可被释放/改写）
        PendingTex(int texId, int level, int x, int y, int w, int h,
                   ByteBuffer src, int rowBytes) {
            this.texId = texId; this.level = level;
            this.x = x; this.y = y; this.w = w; this.h = h;
            this.src = src; this.rowBytes = rowBytes;
        }
    }

    private static final class PendingBuf {
        final int bufId;        // <0=dstHandle 直挂（compat 路径），≥0=facade 解析
        final long dstHandle;   // bufId<0 时的 native 目标柄
        final long dstSize;     // handle 直挂路径的对界上限（facade 路径用 b.size()）
        final long dstOff;
        final ByteBuffer src;   // 同 PendingTex：enqueue 时拷出自持；null=GPU copy
        final long gpuSrcHandle, gpuSrcOff, gpuSize; // src==null 时生效：BufToBuf GPU 拷贝
        PendingBuf(int bufId, long dstHandle, long dstSize, long dstOff,
                   ByteBuffer src, long gpuSrcHandle, long gpuSrcOff, long gpuSize) {
            this.bufId = bufId; this.dstHandle = dstHandle; this.dstSize = dstSize;
            this.dstOff = dstOff; this.src = src;
            this.gpuSrcHandle = gpuSrcHandle; this.gpuSrcOff = gpuSrcOff;
            this.gpuSize = gpuSize;
        }
    }

    private final List<PendingTex> pending = new ArrayList<>();
    private final List<PendingBuf> pendingBuf = new ArrayList<>();
    private final long[] ring = new long[RING];
    private final long[] cap = new long[RING];
    @SuppressWarnings("unchecked")
    private final List<Long>[] retired = new List[RING]; // 扩容退下的 handle，按槽延迟释放
    private int slot = RING - 1; // 首个 flush 落在 slot 0
    private long off;
    private long lastCb;         // 槽位推进锚点：新 cb=新帧才换槽（帧内多 flush 同槽续排）
    private long stagedThisCb;   // 本 cb 已 stage 字节（FLUSH_QUOTA 计数）
    private final long[] usedHi = new long[RING];   // 离槽用量采样（回缩判据）
    private final int[] loStreak = new int[RING];   // 连续低水位帧数
    private long stageBuf, stageAt; // stage() 出参：本次 src 落点 buf+off（ring 或临时柄）

    /**
     * 入队一条纹理上传。立即从 src 拷出 min(rowBytes*h, src.remaining()) 字节自持，
     * 调用方随后释放源内存也安全。
     */
    public synchronized void enqueueTex(int texId, int level, int x, int y,
                                        int w, int h, ByteBuffer src, int rowBytes) {
        com.pixelonmetal.diag.PomHot.hit("upEnqT");
        if (src == null || w <= 0 || h <= 0 || rowBytes <= 0) return;
        int bytes = (int) Math.min((long) rowBytes * h, src.remaining());
        ByteBuffer copy = ByteBuffer.allocateDirect(Math.max(1, bytes));
        int lim = src.limit();
        src.limit(src.position() + bytes);
        copy.put(src);
        src.limit(lim);
        copy.flip();
        pending.add(new PendingTex(texId, level, x, y, w, h, copy, rowBytes));
    }

    /** 入队一条 buffer 上传（src→dst[dstOff,…)）；bufId 在 flush 时解析 handle。 */
    public synchronized void enqueueBuf(int bufId, long dstOff, ByteBuffer src) {
        com.pixelonmetal.diag.PomHot.hit("upEnqB");
        if (src == null || dstOff < 0 || !src.hasRemaining()) return;
        ByteBuffer copy = ByteBuffer.allocateDirect(src.remaining());
        copy.put(src);
        copy.flip();
        pendingBuf.add(new PendingBuf(bufId, 0, 0, dstOff, copy, 0, 0, 0));
    }

    /**
     * compat 路径：native 柄直挂入队（srcAddr 裸地址→自持拷贝）。
     * 治 P2-I9 竞态族——compat 曾用 pomBufUpload contents() 直写存活柄，
     * 对在飞 cb 的 GPU 读无序（水面移动条纹/破坏半屏闪的统一根因）。
     */
    public synchronized void enqueueBufHandle(long dstHandle, long dstSize,
                                              long dstOff, long srcAddr, long size) {
        com.pixelonmetal.diag.PomHot.hit("upEnqB");
        if (dstHandle == 0 || srcAddr == 0 || dstOff < 0 || size <= 0
                || dstOff + size > dstSize) return;
        ByteBuffer copy = ByteBuffer.allocateDirect((int) size);
        MemoryUtil.memCopy(srcAddr, MemoryUtil.memAddress(copy), size);
        pendingBuf.add(new PendingBuf(-1, dstHandle, dstSize, dstOff, copy, 0, 0, 0));
        bumpGen(dstHandle);   // L2v2：同柄内容代际++（合并索引缓存判净键）
    }

    /** compat 路径：GPU BufToBuf 拷贝入队（同 cb 保序，零 CPU 往返）。 */
    public synchronized void enqueueBufCopy(long srcHandle, long srcOff,
                                            long dstHandle, long dstSize,
                                            long dstOff, long size) {
        com.pixelonmetal.diag.PomHot.hit("upEnqB");
        if (srcHandle == 0 || dstHandle == 0 || srcOff < 0 || dstOff < 0
                || size <= 0 || dstOff + size > dstSize) return;
        pendingBuf.add(new PendingBuf(-1, dstHandle, dstSize, dstOff, null,
                srcHandle, srcOff, size));
        bumpGen(dstHandle);   // L2v2：同柄内容代际++
    }

    // ---- L2v2 合并索引缓存支撑：同柄内容代际 + pending 覆盖视图 ----

    /** 同柄写代际：enqueueBufHandle/enqueueBufCopy 各 ++（facade 路径的
     *  enqueueBuf 按 bufId 解析——chunk ibo 不会走它，不入键）。 */
    private final java.util.HashMap<Long, Long> bufGen = new java.util.HashMap<>();
    private void bumpGen(long h) { bufGen.merge(h, 1L, Long::sum); }
    public synchronized long genOf(long h) { return bufGen.getOrDefault(h, 0L); }

    /** 该柄最近一次已编码写所在的 cb 序号（shared contents 要等其 GPU
     *  完成才对 CPU 可见——合并索引烘焙的 base 可读性判据）。 */
    private final java.util.HashMap<Long, Long> bufLand = new java.util.HashMap<>();
    public synchronized long landSeqOf(long h) { return bufLand.getOrDefault(h, 0L); }

    /**
     * L2v2 烘焙源解算：把 dstHandle 的 pending 写滤成 (dstOff,srcPtr,len)
     * 三元组表（入队序=新度序，后写覆盖先写）。srcPtr = 该写的有效 CPU
     * 字节地址——CPU 时序上最权威的新数据（blit 未落 ibo 而 base contents
     * 必陈旧；拷本/源柄 contents 才是将写入的真实字节）。
     * @return span 数（每项 out[i*3]={dstOff,srcPtr,len}）；-1=超出 out 容量、
     *         GPU-copy 源柄自身挂写或不可读→复合，调用方本帧回退 BVN。
     */
    public synchronized int pendingSpans(long dstH, long[] out) {
        int k = 0;
        for (PendingBuf p : pendingBuf) {
            if (p.dstHandle != dstH) continue;
            if (k * 3 + 3 > out.length) return -1;
            if (p.src != null) {
                out[k * 3] = p.dstOff;
                out[k * 3 + 1] = MemoryUtil.memAddress(p.src);
                out[k * 3 + 2] = p.src.remaining();
            } else {
                if (hasPendingTo(p.gpuSrcHandle)) return -1; // 源柄自身挂写→复合
                long sp = PomBridge.pomBufContents(p.gpuSrcHandle);
                if (sp == 0) return -1;
                out[k * 3] = p.dstOff;
                out[k * 3 + 1] = sp + p.gpuSrcOff;
                out[k * 3 + 2] = p.gpuSize;
            }
            k++;
        }
        return k;
    }

    private boolean hasPendingTo(long h) {
        for (PendingBuf q : pendingBuf) if (q.dstHandle == h) return true;
        return false;
    }

    public synchronized int pendingCount() { return pending.size() + pendingBuf.size(); }

    /**
     * R1 紧急落地：把 dstHandle 命中的 CPU 字节上传立即 memcpy 进 dst 并摘队
     * （expandFan 的 pomBufContents 直读先决——flush 编码的 blit 在 GPU 时间线
     * 落地，CPU encode 时读会拿到陈旧数据）。shared 存储 CPU 写等价于 blit。
     * GPU BufToBuf 项（src==null）无法 CPU 落地，保留走原路径。
     * @return true=至少摘了一条（调用方计数）
     */
    public synchronized boolean applyBufCpu(long dstHandle, long dstPtr, long dstCap) {
        if (pendingBuf.isEmpty() || dstPtr == 0) return false;
        boolean applied = false;
        for (java.util.Iterator<PendingBuf> it = pendingBuf.iterator(); it.hasNext();) {
            PendingBuf p = it.next();
            if (p.src == null) continue;                     // GPU 拷贝不可直写
            long dstH = p.dstHandle;
            if (p.bufId >= 0) {
                PomBuffer b = PomFacade.resolveBuf(p.bufId); // flush 同款惰性补票
                if (b == null || b.released()) continue;
                dstH = b.handle();
            }
            if (dstH != dstHandle || !p.src.hasRemaining()) continue;
            if (p.dstOff + p.src.remaining() > dstCap) continue; // 越界项留原路径判 stale
            MemoryUtil.memCopy(MemoryUtil.memAddress(p.src),
                    dstPtr + p.dstOff, p.src.remaining());
            it.remove();
            applied = true;
            com.pixelonmetal.diag.PomHot.hit("upCpu"); // CPU 直写落地（fan 先决路径）
        }
        return applied;
    }

    /** 归因探针：staging ring 名义容量和（MB 级 Metal 占用分解用）。 */
    public synchronized long stagingBytes() {
        long s = 0; for (long c : cap) s += c; return s;
    }

    /**
     * 当前 cb 内编码全部 pending 上传（cb 建立时 + draw 前有 pending 时调）。
     * cb=0 或桥未 READY 时丢弃 pending（不跨帧挂起；下一次 texImage 会重传）。
     * 新 cb → 推进 ring 槽位 + 复用槽退休表集中释放（同槽上次使用在 RING 帧前，
     * 已越过在飞窗口）。
     */
    public synchronized void flush(long cb) {
        if (pending.isEmpty() && pendingBuf.isEmpty()) return;
        if (cb == 0 || PomBridge.state() != PomBridge.State.READY) {
            pending.clear();
            pendingBuf.clear();
            return;
        }
        if (cb != lastCb) {
            lastCb = cb;
            stagedThisCb = 0;
            // 离槽用量采样 + 低水位回缩（G1：高峰水位不再沉淀为常态水位）。
            // 退下的柄进本槽退休表——RING 帧后复用同槽时释放（越在飞窗口）。
            usedHi[slot] = off;
            if (cap[slot] > DEFAULT_CAP && usedHi[slot] <= cap[slot] / 4) {
                if (++loStreak[slot] >= SHRINK_AFTER && ring[slot] != 0) {
                    List<Long> dead = retired[slot];
                    if (dead == null) retired[slot] = dead = new ArrayList<>();
                    dead.add(ring[slot]);
                    ring[slot] = 0; cap[slot] = 0; loStreak[slot] = 0;
                    com.pixelonmetal.facade.PomStats.hit("stagingShrink");
                }
            } else loStreak[slot] = 0;
            slot = (slot + 1) % RING;
            off = 0;
            List<Long> dead = retired[slot];
            if (dead != null) {
                for (long h : dead) PomBridge.pomRelease(h);
                dead.clear();
            }
        }
        // G1③：每 cb staging 配额——超量保留尾段下帧重试（尖峰分帧而非单帧爆顶；
        // 帧内 draw 前 flush 撞配额时该帧采到未上传纹理=一帧近似，尖峰期可接受）。
        if (stagedThisCb >= FLUSH_QUOTA) return;
        com.pixelonmetal.diag.PomHot.hit("upFlush");
        long enc = PomBridge.pomBlitBegin(cb);
        if (enc == 0) {
            pending.clear();
            pendingBuf.clear();
            return;
        }
        // P2-M4 修订：stage() 失败（预算/容量瞬时压力）不再丢弃——首败即停、
        // 保留未处理尾段下轮 flush 重试（保序不丢；ATM9 ~20 万次 sprite 上传在
        // stitch 窗口撞预算尖峰，旧"全清"会把图集上传永久丢空→地形全黑）。
        int bi = 0, ti = 0;
        try {
            for (; bi < pendingBuf.size(); bi++) {
                PendingBuf p = pendingBuf.get(bi);
                long dstH;
                long dstCap;
                if (p.bufId >= 0) {
                    PomBuffer b = PomFacade.resolveBuf(p.bufId); // 惰性补票：pre-bridge 上传不丢
                    if (b == null) {
                        // 影子仍在=物化暂败（预算尖峰）→ 保留重试；无影子=死 id → 丢
                        if (PomFacade.bufSizes.get(p.bufId) != null) {
                            com.pixelonmetal.facade.PomStats.hit("stageFail"); break;
                        }
                        continue;
                    }
                    if (b.handle() == 0 || b.released()) continue;
                    dstH = b.handle();
                    dstCap = b.size();
                } else {
                    dstH = p.dstHandle;      // compat 直挂：enqueue 时已对界
                    dstCap = p.dstSize;
                }
                if (p.src == null) {         // GPU BufToBuf（零 staging 往返）
                    PomBridge.pomBlitCopyBufToBuf(enc, p.gpuSrcHandle, dstH,
                            p.gpuSrcOff, p.dstOff, p.gpuSize);
                    bufLand.put(dstH, PomDrawEngine.commitSeqNext()); // L2v2 落地序号
                    continue;
                }
                if (p.dstOff < 0 || p.dstOff + p.src.remaining() > dstCap) {
                    com.pixelonmetal.facade.PomStats.hit("uploadStale");
                    continue;
                }
                if (stagedThisCb >= FLUSH_QUOTA) break;   // 配额满保尾下帧
                if (!stage(p.src)) { com.pixelonmetal.facade.PomStats.hit("stageFail"); break; }
                PomBridge.pomBlitCopyBufToBuf(enc, stageBuf, dstH,
                        stageAt, p.dstOff, p.src.remaining());
                bufLand.put(dstH, PomDrawEngine.commitSeqNext());     // L2v2 落地序号
            }
            for (; ti < pending.size(); ti++) {
                PendingTex p = pending.get(ti);
                PomTexture t = PomFacade.resolveTex(p.texId); // 惰性补票（mainRenderTarget 等）
                if (t == null) {
                    // texDims 影子仍在=物化暂败（预算尖峰）→ 保留重试；无影子=死 id → 丢
                    if (PomFacade.texDims.get(p.texId) != null) {
                        com.pixelonmetal.facade.PomStats.hit("stageFail"); break;
                    }
                    continue;
                }
                if (t.handle() == 0 || t.released()) continue;
                // P2-M1：入队后对象被 orphan/重定义时按解析后的实际尺寸再对界——
                // 旧尺寸数据拷进更小的新柄会触发 Metal blit 越界校验（进程炸）。
                int lw = Math.max(1, t.width() >> p.level), lh = Math.max(1, t.height() >> p.level);
                if (p.level < 0 || p.level >= t.mipLevels() || p.x < 0 || p.y < 0
                        || p.x + p.w > lw || p.y + p.h > lh) {
                    com.pixelonmetal.facade.PomStats.hit("uploadStale");
                    continue;
                }
                if (stagedThisCb >= FLUSH_QUOTA) break;   // 配额满保尾下帧
                if (!stage(p.src)) { com.pixelonmetal.facade.PomStats.hit("stageFail"); break; }
                PomBridge.pomBlitCopyBufToTex(enc, stageBuf, t.handle(),
                        p.level, p.x, p.y, p.w, p.h, stageAt, p.rowBytes);
            }
        } finally {
            PomBridge.pomEncEnd(enc);
            // 只清已处理前缀，未处理尾段留到下一次 flush 重试。
            if (bi > 0) pendingBuf.subList(0, bi).clear();
            if (ti > 0) pending.subList(0, ti).clear();
        }
        com.pixelonmetal.facade.PomStats.hit("uploadFlush");
    }

    /** src 拷入 staging；成功置 stageBuf/stageAt（ring 槽内或超大临时柄）。 */
    private boolean stage(ByteBuffer src) {
        com.pixelonmetal.diag.PomHot.hit("upStage");
        stageBuf = 0; stageAt = -1;
        int bytes = src.remaining();
        // G1④：>MAX_CAP 单传走临时 staging——不撑大 ring 上限；用完进本槽
        // 退休表随槽延迟释放（同 cb 保序，越在飞窗口安全）。
        if (bytes > MAX_CAP) {
            if (!PomBudget.allow(bytes)) return false;
            long tmp = PomBridge.pomBufCreate(PomBridge.device(), bytes, 0);
            if (tmp == 0) return false;
            long base = PomBridge.pomBufContents(tmp);
            if (base == 0) { PomBridge.pomRelease(tmp); return false; }
            MemoryUtil.memCopy(MemoryUtil.memAddress(src), base, bytes);
            List<Long> dead = retired[slot];
            if (dead == null) retired[slot] = dead = new ArrayList<>();
            dead.add(tmp);
            com.pixelonmetal.facade.PomStats.add("bufAlloc.staging", bytes);
            stageBuf = tmp; stageAt = 0;
            stagedThisCb += bytes;
            return true;
        }
        if (!ensureCap(slot, bytes)) return false;
        long base = PomBridge.pomBufContents(ring[slot]);
        if (base == 0) return false;
        MemoryUtil.memCopy(MemoryUtil.memAddress(src), base + off, bytes);
        stageBuf = ring[slot]; stageAt = off;
        off = align(off + bytes);
        stagedThisCb += bytes;
        return true;
    }

    /**
     * 本槽容量不足时扩容（旧 handle 进本槽退休表——同帧已编码的 blit
     * 仍引用它，必须活到下次复用）。扩容后 off 续排（旧数据已编码锁在旧 buf 上）。
     */
    private boolean ensureCap(int s, int bytes) {
        if (ring[s] != 0 && off + bytes <= cap[s]) return true;
        if (ring[s] != 0) {
            List<Long> dead = retired[s];
            if (dead == null) retired[s] = dead = new ArrayList<>();
            dead.add(ring[s]);
            ring[s] = 0;
            // G1：满槽换缓冲而非无限倍增——want 超上限则清 off/cap 起新，
            // 本帧已编码段随旧柄退休（保序），不再放大水位。
            if (align(off + bytes) > MAX_CAP) { off = 0; cap[s] = 0; }
        }
        // P2-M4 修复：原 need=align(off+bytes) 恰好等于当前需求、零余量——
        // stitch 窗口 ~20 万 sprite 上传时每项触发一次扩容（O(n²) 分配，
        // 实测累计 353GB → retired 积压 19.3GB → currentAllocatedSize 尖峰）。
        // 改为倍增：至少翻倍上次容量，并给本次需求留 2 倍头。
        long prevCap = cap[s] > 0 ? cap[s] : DEFAULT_CAP;
        long want = align(off + bytes);
        long need = Math.min(Math.max(DEFAULT_CAP, Math.max(want, prevCap * 2)), MAX_CAP);
        if (need < want) return false; // 上限截断仍装不下——bytes≤MAX_CAP 且 off=0 后不会到这
        ring[s] = PomBudget.allow(need) ? PomBridge.pomBufCreate(PomBridge.device(), need, 0) : 0; // 0=storageModeShared
        if (ring[s] == 0) { cap[s] = 0; return false; }
        com.pixelonmetal.facade.PomStats.add("bufAlloc.staging", need);
        cap[s] = need;
        return true;
    }

    private static long align(long v) { return (v + ALIGN - 1) & -ALIGN; }
}
