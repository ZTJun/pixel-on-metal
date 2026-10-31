// pixel-on-metal — render pass / render encoder / blit encoder / draw 组
// 语义见 SPI_MAP §E2-E3：pass 边界由 Java 侧 drawFbo 切换驱动；
// 任一时刻至多一个活跃 encoder（调用方责任，native 不查）。

import Cocoa
import Metal
import QuartzCore

// MARK: - render pass descriptor（Java 侧按附件表物化）

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomPassDescCreate")
public func pomPassDescCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    autoreleasepool { pomRetain(MTLRenderPassDescriptor()) }
}

// attach: 0=color,1=depth,2=stencil; load/store: MTL LoadAction/StoreAction raw
// G4：level/slice 由 Java 附件表透传（mip 级/层附件）。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomPassSetColor")
public func pomPassSetColor(_ env: UnsafeMutablePointer<JNIEnv?>?,
                            _ clazz: UnsafeMutableRawPointer?,
                            _ pdH: Int64, _ index: Int32, _ texH: Int64,
                            _ load: Int32, _ store: Int32,
                            _ level: Int32, _ slice: Int32,
                            _ r: Double, _ g: Double, _ b: Double, _ a: Double) {
    autoreleasepool {
        guard let pd = pomObj(pdH, as: MTLRenderPassDescriptor.self),
              let tex = pomObj(texH, as: MTLTexture.self),
              index >= 0 && index < 8,
              level >= 0 && level < tex.mipmapLevelCount,
              slice >= 0,
              let att = pd.colorAttachments[Int(index)] else {
            setError(40, "pomPassSetColor: bad args")
            return
        }
        att.texture = tex
        att.level = Int(level)
        att.slice = Int(slice)
        att.loadAction = MTLLoadAction(rawValue: UInt(load)) ?? .dontCare
        att.storeAction = MTLStoreAction(rawValue: UInt(store)) ?? .store
        att.clearColor = MTLClearColor(red: r, green: g, blue: b, alpha: a)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomPassSetDepth")
public func pomPassSetDepth(_ env: UnsafeMutablePointer<JNIEnv?>?,
                            _ clazz: UnsafeMutableRawPointer?,
                            _ pdH: Int64, _ texH: Int64,
                            _ load: Int32, _ store: Int32, _ clearDepth: Double,
                            _ level: Int32, _ slice: Int32) {
    autoreleasepool {
        guard let pd = pomObj(pdH, as: MTLRenderPassDescriptor.self) else {
            setError(44, "pomPassSetDepth: bad pd \(pdH)")
            return
        }
        pd.depthAttachment?.texture = pomObj(texH, as: MTLTexture.self)
        pd.depthAttachment?.level = Int(level)
        pd.depthAttachment?.slice = Int(slice)
        pd.depthAttachment?.loadAction = MTLLoadAction(rawValue: UInt(load)) ?? .dontCare
        pd.depthAttachment?.storeAction = MTLStoreAction(rawValue: UInt(store)) ?? .store
        pd.depthAttachment?.clearDepth = clearDepth
    }
}

// G2：stencil 附件接线——与 depth 同构（clearStencil 为 GL 整数清值）。
// DS 合并格式（d32s8）由 Java 侧保证 stencil.texture==depth.texture。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomPassSetStencil")
public func pomPassSetStencil(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ pdH: Int64, _ texH: Int64,
                              _ load: Int32, _ store: Int32, _ clearStencil: Int32,
                              _ level: Int32, _ slice: Int32) {
    autoreleasepool {
        guard let pd = pomObj(pdH, as: MTLRenderPassDescriptor.self) else {
            setError(45, "pomPassSetStencil: bad pd \(pdH)")
            return
        }
        pd.stencilAttachment?.texture = pomObj(texH, as: MTLTexture.self)
        pd.stencilAttachment?.level = Int(level)
        pd.stencilAttachment?.slice = Int(slice)
        pd.stencilAttachment?.loadAction = MTLLoadAction(rawValue: UInt(load)) ?? .dontCare
        pd.stencilAttachment?.storeAction = MTLStoreAction(rawValue: UInt(store)) ?? .store
        pd.stencilAttachment?.clearStencil = UInt32(bitPattern: clearStencil)
    }
}

// MARK: - render encoder 生命周期

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeBegin")
public func pomRpeBegin(_ env: UnsafeMutablePointer<JNIEnv?>?,
                        _ clazz: UnsafeMutableRawPointer?,
                        _ cbH: Int64, _ pdH: Int64) -> Int64 {
    autoreleasepool {
        guard let cb = pomObj(cbH, as: MTLCommandBuffer.self),
              let pd = pomObj(pdH, as: MTLRenderPassDescriptor.self),
              let enc = cb.makeRenderCommandEncoder(descriptor: pd) else {
            return failH(41, "pomRpeBegin failed")
        }
        return pomRetain(enc)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomEncEnd")
public func pomEncEnd(_ env: UnsafeMutablePointer<JNIEnv?>?,
                      _ clazz: UnsafeMutableRawPointer?,
                      _ encH: Int64) {
    autoreleasepool {
        if let e = pomObj(encH, as: MTLRenderCommandEncoder.self) { e.endEncoding() }
        else if let e = pomObj(encH, as: MTLBlitCommandEncoder.self) { e.endEncoding() }
        pomReleaseHandle(encH)
    }
}

// MARK: - encoder setters（state 快照下推；descriptor 打包参数由 Java 侧约定）

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetPipeline")
public func pomRpeSetPipeline(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ encH: Int64, _ psH: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self),
              let p = pomObj(psH, as: MTLRenderPipelineState.self) else { return }
        e.setRenderPipelineState(p)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetDss")
public func pomRpeSetDss(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ encH: Int64, _ dssH: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self),
              let d = pomObj(dssH, as: MTLDepthStencilState.self) else { return }
        e.setDepthStencilState(d)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetVertexBuffer")
public func pomRpeSetVertexBuffer(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                  _ clazz: UnsafeMutableRawPointer?,
                                  _ encH: Int64, _ index: Int32,
                                  _ bufH: Int64, _ offset: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self),
              let b = pomObj(bufH, as: MTLBuffer.self) else { return }
        e.setVertexBuffer(b, offset: Int(offset), index: Int(index))
    }
}

// P1a 修订：fragment 侧 buffer 绑定（UBO>4KB 兜底，R6.5.3）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetFragmentBuffer")
public func pomRpeSetFragmentBuffer(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                    _ clazz: UnsafeMutableRawPointer?,
                                    _ encH: Int64, _ index: Int32,
                                    _ bufH: Int64, _ offset: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else {
            setError(48, "pomRpeSetFragmentBuffer: bad enc \(encH)")
            return
        }
        guard let b = pomObj(bufH, as: MTLBuffer.self) else { return }
        e.setFragmentBuffer(b, offset: Int(offset), index: Int(index))
    }
}

// P1a 修订：vertex 阶段纹理/采样器绑定（R1；tex=0 → 解绑该槽位）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetVertexTexture")
public func pomRpeSetVertexTexture(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                   _ clazz: UnsafeMutableRawPointer?,
                                   _ encH: Int64, _ index: Int32, _ texH: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else {
            setError(45, "pomRpeSetVertexTexture: bad enc \(encH)")
            return
        }
        e.setVertexTexture(pomObj(texH, as: MTLTexture.self), index: Int(index))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetFragmentTexture")
public func pomRpeSetFragmentTexture(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                     _ clazz: UnsafeMutableRawPointer?,
                                     _ encH: Int64, _ index: Int32, _ texH: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else { return }
        e.setFragmentTexture(pomObj(texH, as: MTLTexture.self), index: Int(index))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetVertexSampler")
public func pomRpeSetVertexSampler(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                   _ clazz: UnsafeMutableRawPointer?,
                                   _ encH: Int64, _ index: Int32, _ sampH: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else {
            setError(46, "pomRpeSetVertexSampler: bad enc \(encH)")
            return
        }
        e.setVertexSamplerState(pomObj(sampH, as: MTLSamplerState.self), index: Int(index))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetFragmentSampler")
public func pomRpeSetFragmentSampler(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                     _ clazz: UnsafeMutableRawPointer?,
                                     _ encH: Int64, _ index: Int32, _ sampH: Int64) {
    autoreleasepool {
        // P1a 修订：bad enc 上报错误槽（原静默 return）；smp=0 → 解绑槽位
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else {
            setError(47, "pomRpeSetFragmentSampler: bad enc \(encH)")
            return
        }
        e.setFragmentSamplerState(pomObj(sampH, as: MTLSamplerState.self), index: Int(index))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetVertexBytes")
public func pomRpeSetVertexBytes(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                 _ clazz: UnsafeMutableRawPointer?,
                                 _ encH: Int64, _ index: Int32,
                                 _ ptr: Int64, _ len: Int32) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self),
              ptr != 0, let p = UnsafeRawPointer(bitPattern: Int(ptr)) else { return }
        e.setVertexBytes(p, length: Int(len), index: Int(index))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetFragmentBytes")
public func pomRpeSetFragmentBytes(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                   _ clazz: UnsafeMutableRawPointer?,
                                   _ encH: Int64, _ index: Int32,
                                   _ ptr: Int64, _ len: Int32) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self),
              ptr != 0, let p = UnsafeRawPointer(bitPattern: Int(ptr)) else { return }
        e.setFragmentBytes(p, length: Int(len), index: Int(index))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetViewport")
public func pomRpeSetViewport(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ encH: Int64,
                              _ x: Double, _ y: Double, _ w: Double, _ h: Double,
                              _ zn: Double, _ zf: Double) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else { return }
        e.setViewport(MTLViewport(originX: x, originY: y,
                                  width: w, height: h, znear: zn, zfar: zf))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetScissor")
public func pomRpeSetScissor(_ env: UnsafeMutablePointer<JNIEnv?>?,
                             _ clazz: UnsafeMutableRawPointer?,
                             _ encH: Int64,
                             _ x: Int64, _ y: Int64, _ w: Int64, _ h: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else { return }
        e.setScissorRect(MTLScissorRect(x: Int(x), y: Int(y),
                                        width: Int(w), height: Int(h)))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetBlendColor")
public func pomRpeSetBlendColor(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                _ clazz: UnsafeMutableRawPointer?,
                                _ encH: Int64,
                                _ r: Float, _ g: Float, _ b: Float, _ a: Float) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else { return }
        e.setBlendColor(red: r, green: g, blue: b, alpha: a)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetDepthBias")
public func pomRpeSetDepthBias(_ env: UnsafeMutablePointer<JNIEnv?>?,
                               _ clazz: UnsafeMutableRawPointer?,
                               _ encH: Int64,
                               _ bias: Float, _ slope: Float, _ clamp: Float) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else { return }
        e.setDepthBias(bias, slopeScale: slope, clamp: clamp)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetFillMode")
public func pomRpeSetFillMode(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ encH: Int64, _ mode: Int32) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else { return }
        e.setTriangleFillMode(MTLTriangleFillMode(rawValue: UInt(mode)) ?? .fill)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetCullMode")
public func pomRpeSetCullMode(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ encH: Int64, _ mode: Int32) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else { return }
        e.setCullMode(MTLCullMode(rawValue: UInt(mode)) ?? .none)
    }
}

// P1a 修订（R7/I-1）：winding=MTLWinding raw（clockwise=0/counterClockwise=1，FLIP_VERTEX_Y 后显式化）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeSetFrontFacing")
public func pomRpeSetFrontFacing(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                 _ clazz: UnsafeMutableRawPointer?,
                                 _ encH: Int64, _ winding: Int32) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self) else {
            setError(49, "pomRpeSetFrontFacing: bad enc \(encH)")
            return
        }
        e.setFrontFacing(winding == 0 ? .clockwise : .counterClockwise)
    }
}

// MARK: - draw

// indexType: 0=UInt16,1=UInt32
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeDrawIndexed")
public func pomRpeDrawIndexed(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ encH: Int64,
                              _ prim: Int32, _ indexType: Int32,
                              _ indexBufH: Int64, _ indexOffset: Int64,
                              _ count: Int64) {
    autoreleasepool {
        // ObjC NS_ENUM init?(rawValue:) 不拒绝越界值（open enum 恒成功）——
        // prim/indexType 显式范围校验：0-4=point..triangleStrip，0-1=uint16/uint32。
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self),
              let ib = pomObj(indexBufH, as: MTLBuffer.self),
              prim >= 0 && prim <= 4, indexType >= 0 && indexType <= 1,
              let p = MTLPrimitiveType(rawValue: UInt(prim)),
              let it = MTLIndexType(rawValue: UInt(indexType)) else {
            setError(42, "pomRpeDrawIndexed: bad args (prim=\(prim) indexType=\(indexType))")
            return
        }
        e.drawIndexedPrimitives(type: p, indexCount: Int(count),
                                indexType: it, indexBuffer: ib,
                                indexBufferOffset: Int(indexOffset))
    }
}

/// P2/m3：Embeddium MultiDrawBatch 逐条 baseVertex 索引绘制。
/// baseVertex 语义 = GL drawElementsBaseVertex——顶点读 vbo[baseVertex+index]。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeDrawIndexedBV")
public func pomRpeDrawIndexedBV(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                _ clazz: UnsafeMutableRawPointer?,
                                _ encH: Int64,
                                _ prim: Int32, _ indexType: Int32,
                                _ indexBufH: Int64, _ indexOffset: Int64,
                                _ count: Int64, _ baseVertex: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self),
              let ib = pomObj(indexBufH, as: MTLBuffer.self),
              prim >= 0 && prim <= 4, indexType >= 0 && indexType <= 1,
              let p = MTLPrimitiveType(rawValue: UInt(prim)),
              let it = MTLIndexType(rawValue: UInt(indexType)) else {
            setError(42, "pomRpeDrawIndexedBV: bad args (prim=\(prim) indexType=\(indexType))")
            return
        }
        e.drawIndexedPrimitives(type: p, indexCount: Int(count),
                                indexType: it, indexBuffer: ib,
                                indexBufferOffset: Int(indexOffset),
                                instanceCount: 1, baseVertex: Int(baseVertex),
                                baseInstance: 0)
    }
}

// D29/P2b：Embeddium MultiDrawBatch 单次 JNI 批——三条裸指针列（Java 直传
// MemoryUtil 地址；pElemPtr=i64 地址数组，pElemCount/pBaseVertex=i32 数组），
// native 侧循环 baseVertex 索引绘制，省 N-1 次 JNI round-trip。
// 防御下沉：iboSize/vboSize/vStride 直传，native 复刻 Java 侧逐命令对界
// （elemPtr+count*elem≤iboSize、bv*vStride<vboSize），越界命令 skip 并计数——
// 返回值=(issued<<32)|skipped：issued=真实编码 draw 数（排除 count<=0），
// skipped=range 越界拒传数（Java 侧分别记 chunk.draw/chunk.rangeSkip）；
// -1=参数失败。语义与旧逐命令版等价（count<=0 两版均不计数）。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpeDrawIndexedBVN")
public func pomRpeDrawIndexedBVN(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                 _ clazz: UnsafeMutableRawPointer?,
                                 _ encH: Int64,
                                 _ prim: Int32, _ indexType: Int32,
                                 _ indexBufH: Int64, _ iboSize: Int64,
                                 _ vboSize: Int64, _ vStride: Int64,
                                 _ pElemPtr: Int64, _ pElemCount: Int64,
                                 _ pBaseVertex: Int64, _ n: Int32) -> Int64 {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLRenderCommandEncoder.self),
              let ib = pomObj(indexBufH, as: MTLBuffer.self),
              prim >= 0 && prim <= 4, indexType >= 0 && indexType <= 1, n > 0,
              let p = MTLPrimitiveType(rawValue: UInt(prim)),
              let it = MTLIndexType(rawValue: UInt(indexType)),
              let ep = UnsafeRawPointer(bitPattern: Int(pElemPtr)),
              let ec = UnsafeRawPointer(bitPattern: Int(pElemCount)),
              let bv = UnsafeRawPointer(bitPattern: Int(pBaseVertex)) else {
            setError(53, "pomRpeDrawIndexedBVN: bad args (prim=\(prim) it=\(indexType) n=\(n))")
            return -1
        }
        let elemSize = indexType == 0 ? 2 : 4
        var issued: Int64 = 0, skipped: Int64 = 0
        // L2v2 瘦身两段式：先整批对界预扫（无编码调用的纯循环）——
        // 全合法（常态）则走免逐条校验的快路径，draw 循环只剩
        // count>0 门 + 编码调用（~130ns/draw 是 Metal 编码下限）；
        // 有越界命令（病态/残余）落回逐条校验原路保 skipped 语义。
        var allIn = true
        for i in 0 ..< Int(n) {
            let elemOff = ep.load(fromByteOffset: i * 8, as: Int64.self)
            let count = ec.load(fromByteOffset: i * 4, as: Int32.self)
            let baseV = bv.load(fromByteOffset: i * 4, as: Int32.self)
            if count <= 0 { continue }
            if elemOff < 0 || elemOff + Int64(count) * Int64(elemSize) > iboSize
                || baseV < 0 || Int64(baseV) * vStride >= vboSize {
                allIn = false
                break
            }
        }
        if allIn {
            for i in 0 ..< Int(n) {
                let count = ec.load(fromByteOffset: i * 4, as: Int32.self)
                if count <= 0 { continue }
                e.drawIndexedPrimitives(type: p, indexCount: Int(count),
                                        indexType: it, indexBuffer: ib,
                                        indexBufferOffset: Int(
                                            ep.load(fromByteOffset: i * 8, as: Int64.self)),
                                        instanceCount: 1,
                                        baseVertex: Int(
                                            bv.load(fromByteOffset: i * 4, as: Int32.self)),
                                        baseInstance: 0)
                issued += 1
            }
            return issued << 32
        }
        for i in 0 ..< Int(n) {
            let elemOff = ep.load(fromByteOffset: i * 8, as: Int64.self)
            let count = ec.load(fromByteOffset: i * 4, as: Int32.self)
            let baseV = bv.load(fromByteOffset: i * 4, as: Int32.self)
            // 与 Java 旧路径同判据（drawChunkBatch 原逐命令循环）
            if count <= 0 { continue }
            if elemOff < 0 || elemOff + Int64(count) * Int64(elemSize) > iboSize
                || baseV < 0 || Int64(baseV) * vStride >= vboSize {
                skipped += 1
                continue
            }
            e.drawIndexedPrimitives(type: p, indexCount: Int(count),
                                    indexType: it, indexBuffer: ib,
                                    indexBufferOffset: Int(elemOff),
                                    instanceCount: 1, baseVertex: Int(baseV),
                                    baseInstance: 0)
            issued += 1
        }
        return (issued << 32) | skipped
    }
}

// MARK: - blit

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBlitBegin")
public func pomBlitBegin(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ cbH: Int64) -> Int64 {
    autoreleasepool {
        guard let cb = pomObj(cbH, as: MTLCommandBuffer.self),
              let e = cb.makeBlitCommandEncoder() else {
            return failH(43, "pomBlitBegin failed")
        }
        return pomRetain(e)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBlitCopyTexToBuf")
public func pomBlitCopyTexToBuf(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                _ clazz: UnsafeMutableRawPointer?,
                                _ encH: Int64, _ texH: Int64, _ level: Int32,
                                _ bufH: Int64, _ rowBytes: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLBlitCommandEncoder.self),
              let t = pomObj(texH, as: MTLTexture.self),
              let b = pomObj(bufH, as: MTLBuffer.self) else { return }
        let w = max(1, t.width >> Int(level)), h = max(1, t.height >> Int(level))
        e.copy(from: t, sourceSlice: 0, sourceLevel: Int(level),
               sourceOrigin: MTLOrigin(x: 0, y: 0, z: 0),
               sourceSize: MTLSize(width: w, height: h, depth: 1),
               to: b, destinationOffset: 0,
               destinationBytesPerRow: Int(rowBytes),
               destinationBytesPerImage: Int(rowBytes) * h)
    }
}

// P1a 修订：签名补 dst origin + src offset（texSubImage2D xoffset/yoffset，R6.5.1/B-4）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBlitCopyBufToTex")
public func pomBlitCopyBufToTex(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                _ clazz: UnsafeMutableRawPointer?,
                                _ encH: Int64, _ bufH: Int64, _ texH: Int64,
                                _ level: Int32,
                                _ dstX: Int32, _ dstY: Int32,
                                _ w: Int32, _ h: Int32,
                                _ srcOff: Int64, _ srcRowBytes: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLBlitCommandEncoder.self),
              let b = pomObj(bufH, as: MTLBuffer.self),
              let t = pomObj(texH, as: MTLTexture.self) else { return }
        e.copy(from: b, sourceOffset: Int(srcOff),
               sourceBytesPerRow: Int(srcRowBytes),
               sourceBytesPerImage: Int(srcRowBytes) * Int(h),
               sourceSize: MTLSize(width: Int(w), height: Int(h), depth: 1),
               to: t, destinationSlice: 0, destinationLevel: Int(level),
               destinationOrigin: MTLOrigin(x: Int(dstX), y: Int(dstY), z: 0))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBlitCopyBufToBuf")
public func pomBlitCopyBufToBuf(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                _ clazz: UnsafeMutableRawPointer?,
                                _ encH: Int64, _ srcH: Int64, _ dstH: Int64,
                                _ srcOff: Int64, _ dstOff: Int64, _ size: Int64) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLBlitCommandEncoder.self),
              let s = pomObj(srcH, as: MTLBuffer.self),
              let d = pomObj(dstH, as: MTLBuffer.self) else { return }
        e.copy(from: s, sourceOffset: Int(srcOff),
               to: d, destinationOffset: Int(dstOff), size: Int(size))
    }
}

// R4：区域拷贝——GL blit rect 经 Java 侧翻成 Metal 原点/尺寸后下发。
// w/h 取全幅即等价旧整拷；Metal 校验拒绝越界区，Java 侧已 clamp。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBlitCopyTexToTex")
public func pomBlitCopyTexToTex(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                _ clazz: UnsafeMutableRawPointer?,
                                _ encH: Int64, _ srcH: Int64, _ dstH: Int64,
                                _ sx: Int32, _ sy: Int32,
                                _ dx: Int32, _ dy: Int32,
                                _ w: Int32, _ h: Int32,
                                _ srcLevel: Int32, _ srcSlice: Int32,
                                _ dstLevel: Int32, _ dstSlice: Int32) {
    autoreleasepool {
        guard let e = pomObj(encH, as: MTLBlitCommandEncoder.self),
              let s = pomObj(srcH, as: MTLTexture.self),
              let d = pomObj(dstH, as: MTLTexture.self),
              w > 0, h > 0,
              srcLevel >= 0 && srcLevel < s.mipmapLevelCount,
              dstLevel >= 0 && dstLevel < d.mipmapLevelCount,
              srcSlice >= 0, dstSlice >= 0 else { return }
        e.copy(from: s, sourceSlice: Int(srcSlice), sourceLevel: Int(srcLevel),
               sourceOrigin: MTLOrigin(x: Int(sx), y: Int(sy), z: 0),
               sourceSize: MTLSize(width: Int(w), height: Int(h), depth: 1),
               to: d, destinationSlice: Int(dstSlice), destinationLevel: Int(dstLevel),
               destinationOrigin: MTLOrigin(x: Int(dx), y: Int(dy), z: 0))
    }
}
