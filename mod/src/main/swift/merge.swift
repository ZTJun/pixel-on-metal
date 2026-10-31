import Cocoa
import Metal
import QuartzCore

// MARK: - L2v2 merged index buffer (region,pass) — baseVertex 烘进索引数据

/// L2v2：把 MultiDrawBatch 的 (elemOff,count,baseVertex) 序列烘焙为一条
/// 连续 u32 索引流——dst[w] = srcIdx(elemOff+j*elemSize) + baseVertex。
/// 烘焙后普通 drawIndexedPrimitives(baseVertex:0) 一条顶原批 N 条。
///
/// 源指针由 Java 侧逐命令解出（pSrcPtrs[i] = 该命令 elemOff 处的有效
/// 字节地址：base ibo contents 或 UPLOADS pending src 覆盖；0=无源→skip）。
/// 对界判据与 pomRpeDrawIndexedBVN 同款（elemOff+count*es≤iboSize、
/// baseV*vStride<vboSize），另拒 dst 容量溢出与 baked idx 溢出 u32
/// （后者回滚该命令整段——命令不可半截写入）。
/// 返回 (writtenIdx<<32)|skipped；-1=参数失败。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomMergeBake")
public func pomMergeBake(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ dstBufH: Int64,
                         _ pElemPtr: Int64, _ pElemCount: Int64,
                         _ pBaseVertex: Int64, _ pSrcPtrs: Int64,
                         _ n: Int32, _ srcIdxType: Int32,
                         _ iboSize: Int64, _ vboSize: Int64,
                         _ vStride: Int64, _ dstCap: Int64) -> Int64 {
    autoreleasepool {
        guard let dst = pomObj(dstBufH, as: MTLBuffer.self),
              srcIdxType >= 0 && srcIdxType <= 1, n > 0, dstCap >= 4,
              let ep = UnsafeRawPointer(bitPattern: Int(pElemPtr)),
              let ec = UnsafeRawPointer(bitPattern: Int(pElemCount)),
              let bv = UnsafeRawPointer(bitPattern: Int(pBaseVertex)),
              let sp = UnsafeRawPointer(bitPattern: Int(pSrcPtrs)) else {
            setError(63, "pomMergeBake: bad args (it=\(srcIdxType) n=\(n) cap=\(dstCap))")
            return -1
        }
        let elemSize = srcIdxType == 0 ? 2 : 4
        let dstCapIdx = dstCap >> 2
        let dstBase = dst.contents().assumingMemoryBound(to: UInt32.self)
        var w: Int64 = 0, skipped: Int64 = 0
        for i in 0 ..< Int(n) {
            let elemOff = ep.load(fromByteOffset: i * 8, as: Int64.self)
            let count = ec.load(fromByteOffset: i * 4, as: Int32.self)
            let baseV = bv.load(fromByteOffset: i * 4, as: Int32.self)
            if count <= 0 { continue }
            if elemOff < 0 || elemOff + Int64(count) * Int64(elemSize) > iboSize
                || baseV < 0 || Int64(baseV) * vStride >= vboSize
                || w + Int64(count) > dstCapIdx {
                skipped += 1
                continue
            }
            guard let src = UnsafeRawPointer(bitPattern: Int(
                    sp.load(fromByteOffset: i * 8, as: Int64.self))) else {
                skipped += 1
                continue
            }
            let wStart = w
            var overflow = false
            if srcIdxType == 0 {
                for j in 0 ..< Int(count) {
                    let idx = UInt64(src.loadUnaligned(fromByteOffset: j * 2,
                                                       as: UInt16.self))
                    let baked = idx + UInt64(UInt32(bitPattern: baseV))
                    if baked > UInt64(UInt32.max) { overflow = true; break }
                    dstBase[Int(w)] = UInt32(baked)
                    w += 1
                }
            } else {
                for j in 0 ..< Int(count) {
                    let idx = UInt64(src.loadUnaligned(fromByteOffset: j * 4,
                                                       as: UInt32.self))
                    let baked = idx + UInt64(UInt32(bitPattern: baseV))
                    if baked > UInt64(UInt32.max) { overflow = true; break }
                    dstBase[Int(w)] = UInt32(baked)
                    w += 1
                }
            }
            if overflow { w = wStart; skipped += 1 } // 命令不可半截——整段回滚
        }
        return (w << 32) | skipped
    }
}
