// pixel-on-metal — pipeline/sync 工厂组：lib/fn/rps/vtxDesc/dss/sampler/fence
// （SPI_MAP §E2 :249/253；P1a 新增——此前 rps/dss/fence 句柄无任何产出路径）
// 错误码号段 50-69（libpom 10-19、surface 20-39、encoder 40-49 之外的未占用段）。

import Cocoa
import Metal
import QuartzCore

// MARK: - shader library / function

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomLibCreate")
public func pomLibCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ devH: Int64, _ mslJ: OpaquePointer?) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            return failH(50, "pomLibCreate: bad dev \(devH)")
        }
        guard let msl = pomJString(env, mslJ) else {
            return failH(51, "pomLibCreate: bad msl jstring")
        }
        do {
            // P2d：钉 MSL 3.0 语言版——SPVC 输出域锁定 msl_version=30000，
            // 与 MTLBinaryArchive 落盘产物的语言版一致性前置（版本漂移=缓存失效）。
            let opts = MTLCompileOptions()
            opts.languageVersion = .version3_0
            return pomRetain(try dev.makeLibrary(source: msl, options: opts))
        } catch {
            return failH(51, "makeLibrary failed: \(error.localizedDescription)")
        }
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomFnCreate")
public func pomFnCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                        _ clazz: UnsafeMutableRawPointer?,
                        _ libH: Int64, _ nameJ: OpaquePointer?) -> Int64 {
    autoreleasepool {
        guard let lib = pomObj(libH, as: MTLLibrary.self) else {
            return failH(52, "pomFnCreate: bad lib \(libH)")
        }
        guard let name = pomJString(env, nameJ) else {
            return failH(53, "pomFnCreate: bad name jstring")
        }
        guard let f = lib.makeFunction(name: name) else {
            return failH(53, "pomFnCreate: no function '\(name)'")
        }
        return pomRetain(f)
    }
}

// MARK: - render pipeline state

// P1a 修订：签名补 int colorFmt,int depthFmt,int stencilFmt（B2/R2：附件格式进
// pipeline key；参数值 0=invalid → 对应 attachment 格式不设置；非 0 按
// MTLPixelFormat(rawValue:) 解码，非法值 failH 56）。
// blendDescPacked 位布局（**P1c 定稿 = SPI_MAP §E2a**，替代 P1a 旧布局）：
//   bit 0      blendEnabled
//   bits 1-4   sourceRGBBlendFactor         (MTLBlendFactor raw 0-14)
//   bits 5-8   destinationRGBBlendFactor    (MTLBlendFactor raw)
//   bits 9-11  rgbBlendOperation            (MTLBlendOperation raw 0-4)
//   bits 12-15 sourceAlphaBlendFactor       (MTLBlendFactor raw)
//   bits 16-19 destinationAlphaBlendFactor  (MTLBlendFactor raw)
//   bits 20-22 alphaBlendOperation          (MTLBlendOperation raw)
//   bits 23-26 writeMask                    (MTLColorWriteMask 位或, 全写=15)
// packed==0 = 直通默认（blending 关 + writeMask=.all），整块跳过——
// §E2a 布局下字面解 0 会得到 writeMask=0（全不写），绝不可解。
// vtxDescPacked：0 = 无 vertexDescriptor；非 0 = retained MTLVertexDescriptor
// 句柄（E1 句柄模型，由 pomVtxDescCreate 产出；§E2a 禁传小整数——
// 小整数会被 pomObj 当野指针解引用崩溃，契约层面由 Java 保证传真句柄）。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRpsCreate")
public func pomRpsCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ devH: Int64, _ vfnH: Int64, _ ffnH: Int64,
                         _ blendDescPacked: Int64, _ vtxDescPacked: Int64,
                         _ colorFmt: Int32, _ depthFmt: Int32,
                         _ stencilFmt: Int32) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            return failH(54, "pomRpsCreate: bad dev \(devH)")
        }
        guard let vfn = pomObj(vfnH, as: MTLFunction.self) else {
            return failH(55, "pomRpsCreate: bad vfn \(vfnH)")
        }
        let d = MTLRenderPipelineDescriptor()
        d.vertexFunction = vfn
        // ffn=0 → fragmentFunction=nil（depth-only pass 在 Metal 合法）
        d.fragmentFunction = pomObj(ffnH, as: MTLFunction.self)
        if colorFmt != 0 {
            guard let pf = MTLPixelFormat(rawValue: UInt(colorFmt)) else {
                return failH(56, "pomRpsCreate: bad colorFmt \(colorFmt)")
            }
            let att: MTLRenderPipelineColorAttachmentDescriptor? = d.colorAttachments[0]
            att?.pixelFormat = pf
        }
        if depthFmt != 0 {
            guard let pf = MTLPixelFormat(rawValue: UInt(depthFmt)) else {
                return failH(56, "pomRpsCreate: bad depthFmt \(depthFmt)")
            }
            d.depthAttachmentPixelFormat = pf
        }
        if stencilFmt != 0 {
            guard let pf = MTLPixelFormat(rawValue: UInt(stencilFmt)) else {
                return failH(56, "pomRpsCreate: bad stencilFmt \(stencilFmt)")
            }
            d.stencilAttachmentPixelFormat = pf
        }
        if blendDescPacked != 0 {
            // §E2a 定稿位段（shift/mask 见上方注释）
            let att: MTLRenderPipelineColorAttachmentDescriptor? = d.colorAttachments[0]
            att?.isBlendingEnabled = (blendDescPacked & 1) != 0
            if let f = MTLBlendFactor(rawValue: UInt((blendDescPacked >> 1) & 0xF)) {
                att?.sourceRGBBlendFactor = f
            }
            if let f = MTLBlendFactor(rawValue: UInt((blendDescPacked >> 5) & 0xF)) {
                att?.destinationRGBBlendFactor = f
            }
            if let f = MTLBlendOperation(rawValue: UInt((blendDescPacked >> 9) & 0x7)) {
                att?.rgbBlendOperation = f
            }
            if let f = MTLBlendFactor(rawValue: UInt((blendDescPacked >> 12) & 0xF)) {
                att?.sourceAlphaBlendFactor = f
            }
            if let f = MTLBlendFactor(rawValue: UInt((blendDescPacked >> 16) & 0xF)) {
                att?.destinationAlphaBlendFactor = f
            }
            if let f = MTLBlendOperation(rawValue: UInt((blendDescPacked >> 20) & 0x7)) {
                att?.alphaBlendOperation = f
            }
            // writeMask：契约序 red=1|green=2|blue=4|alpha=8 → MTL raw 序
            // alpha=1|blue=2|green=4|red=8（半字节反转，勿直 cast——实测吞红通道）
            let wm = UInt((blendDescPacked >> 23) & 0xF)
            att?.writeMask = MTLColorWriteMask(rawValue:
                ((wm & 1) << 3) | ((wm & 2) << 1) | ((wm & 4) >> 1) | ((wm & 8) >> 3))
        }
        if let vd = pomObj(vtxDescPacked, as: MTLVertexDescriptor.self) {
            d.vertexDescriptor = vd
        }
        // P2d G5：装载中的 archive 记录本次编译产物（serialize 后即磁盘缓存）
        if let arch = pomCurArchive { d.binaryArchives = [arch] }
        do {
            return pomRetain(try dev.makeRenderPipelineState(descriptor: d))
        } catch {
            return failH(57, "makeRenderPipelineState failed: \(error.localizedDescription)")
        }
    }
}

// MARK: - binary archive（P2d G5：RPS 编译产物磁盘缓存——二次启动免重编）
//
// 单例槽位 pomCurArchive：open 时装载既有文件（不存在=新建空档），此后
// 所有 makeRenderPipelineState 自动把编译产物记入；Java 周期调 save 落盘。
// 设备/OS 不匹配由 Metal 自身判存（miss 即静默重编，不炸）。

private var pomCurArchive: MTLBinaryArchive?

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBinArchiveOpen")
public func pomBinArchiveOpen(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ devH: Int64, _ pathJ: OpaquePointer?) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            return failH(60, "pomBinArchiveOpen: bad dev \(devH)")
        }
        let desc = MTLBinaryArchiveDescriptor()
        if let path = pomJString(env, pathJ), !path.isEmpty,
           FileManager.default.fileExists(atPath: path) {
            desc.url = URL(fileURLWithPath: path)
        }
        do {
            let arch = try dev.makeBinaryArchive(descriptor: desc)
            pomCurArchive = arch
            return pomRetain(arch)
        } catch {
            return failH(60, "makeBinaryArchive: \(error.localizedDescription)")
        }
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBinArchiveSave")
public func pomBinArchiveSave(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ archH: Int64, _ pathJ: OpaquePointer?) -> Int64 {
    autoreleasepool {
        guard let arch = pomObj(archH, as: MTLBinaryArchive.self),
              let path = pomJString(env, pathJ), !path.isEmpty else {
            return failH(61, "pomBinArchiveSave: bad args")
        }
        do {
            try arch.serialize(to: URL(fileURLWithPath: path))
            return 1
        } catch {
            // I-31：周期 save 在无新增编译产物时 serialize 抛
            // "Nothing to serialize"——磁盘 archive 已含全部产物，
            // 属正常空档非错误：返 2 不写错误槽（原行为把良性空档
            // 灌进 pomLastError → PRES_ERR 遥测噪声遮蔽真 present 失败）。
            if (error as NSError).localizedDescription.contains("Nothing to serialize") {
                return 2
            }
            return failH(61, "serialize: \(error.localizedDescription)")
        }
    }
}

// MARK: - vertex descriptor（P1c 定稿，SPI_MAP §E2/§E2a）

// attribsPtr → jint[]，[mtlVertexFormat raw, offset, bufferIndex]×N 三联，
//   attribute 槽位 = 数组位置 i（position 序即槽位序；format raw=0/invalid →
//   跳过该槽保持 .invalid，等价 GL disable attrib / 稀疏槽位占位）。
// layoutsPtr → jint[]，[bufferIndex, stride, stepRate]×M 三联；
//   stepRate=0 → MTLVertexStepFunction.perVertex（stepRate 无意义置 1），
//   stepRate>0 → .perInstance 且 stepRate=该值。
// 返回 retained MTLVertexDescriptor 句柄（E1 模型，pomRelease 释放）；
// 0 = 失败 + 错误槽。count=0 且 ptr=0 → 合法，产出空 descriptor
// （[[vertex_id]]-only shader / depth-only pass 用）。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomVtxDescCreate")
public func pomVtxDescCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                             _ clazz: UnsafeMutableRawPointer?,
                             _ attribCount: Int32, _ attribsPtr: Int64,
                             _ layoutCount: Int32, _ layoutsPtr: Int64) -> Int64 {
    autoreleasepool {
        let vd = MTLVertexDescriptor()
        if attribCount != 0 {
            guard attribCount > 0, attribCount <= 31, attribsPtr != 0,
                  let a = UnsafeRawPointer(bitPattern: Int(attribsPtr))?
                              .assumingMemoryBound(to: Int32.self) else {
                return failH(63, "pomVtxDescCreate: bad attrib args " +
                                 "(count=\(attribCount) ptr=\(attribsPtr))")
            }
            for i in 0..<Int(attribCount) {
                let fmtRaw = a[i * 3], off = a[i * 3 + 1], bufIdx = a[i * 3 + 2]
                if fmtRaw == 0 { continue }  // invalid = 槽位留空（disable 语义）
                // 注意：ObjC NS_ENUM 的 init?(rawValue:) 不拒绝越界值
                // （open enum 恒成功）——有效值域 1...55（SDK max=floatRGB9E5=55）
                // 必须显式范围检查，否则垃圾 fmt 会静默进 descriptor。
                guard fmtRaw >= 1 && fmtRaw <= 55,
                      let f = MTLVertexFormat(rawValue: UInt(fmtRaw)),
                      off >= 0, bufIdx >= 0, bufIdx < 31,
                      let att = vd.attributes[i] else {
                    return failH(64, "pomVtxDescCreate: bad attrib[\(i)] " +
                                     "fmt=\(fmtRaw) off=\(off) buf=\(bufIdx)")
                }
                att.format = f
                att.offset = Int(off)
                att.bufferIndex = Int(bufIdx)
            }
        }
        if layoutCount != 0 {
            guard layoutCount > 0, layoutCount <= 31, layoutsPtr != 0,
                  let l = UnsafeRawPointer(bitPattern: Int(layoutsPtr))?
                              .assumingMemoryBound(to: Int32.self) else {
                return failH(65, "pomVtxDescCreate: bad layout args " +
                                 "(count=\(layoutCount) ptr=\(layoutsPtr))")
            }
            for i in 0..<Int(layoutCount) {
                let bufIdx = l[i * 3], stride = l[i * 3 + 1], stepRate = l[i * 3 + 2]
                guard bufIdx >= 0, bufIdx < 31, stride >= 0,
                      let lay = vd.layouts[Int(bufIdx)] else {
                    return failH(66, "pomVtxDescCreate: bad layout[\(i)] " +
                                     "buf=\(bufIdx) stride=\(stride)")
                }
                lay.stride = Int(stride)
                if stepRate > 0 {
                    lay.stepFunction = .perInstance
                    lay.stepRate = Int(stepRate)
                } else {
                    lay.stepFunction = .perVertex
                    lay.stepRate = 1
                }
            }
        }
        return pomRetain(vd)
    }
}

// MARK: - depth stencil state

// stencilPacked 位布局（P1a 约定；0 = 无 stencil——vanilla 无调用面，浅实现）：
//   bits 0-2   front.stencilCompareFunction    (MTLCompareFunction raw 0-7)
//   bits 3-5   front.stencilFailureOperation   (MTLStencilOperation raw 0-7)
//   bits 6-8   front.depthFailureOperation
//   bits 9-11  front.depthStencilPassOperation
//   bits 16-18 back.stencilCompareFunction
//   bits 19-21 back.stencilFailureOperation
//   bits 22-24 back.depthFailureOperation
//   bits 25-27 back.depthStencilPassOperation
//   bits 32-39 front.readMask   bits 40-47 front.writeMask
//   bits 48-55 back.readMask    bits 56-63 back.writeMask
private func pomStencilDesc(_ lo: Int64,
                            _ readMask: UInt32, _ writeMask: UInt32) -> MTLStencilDescriptor {
    let s = MTLStencilDescriptor()
    s.stencilCompareFunction = MTLCompareFunction(rawValue: UInt(lo & 0x7)) ?? .always
    s.stencilFailureOperation = MTLStencilOperation(rawValue: UInt((lo >> 3) & 0x7)) ?? .keep
    s.depthFailureOperation = MTLStencilOperation(rawValue: UInt((lo >> 6) & 0x7)) ?? .keep
    s.depthStencilPassOperation = MTLStencilOperation(rawValue: UInt((lo >> 9) & 0x7)) ?? .keep
    s.readMask = readMask
    s.writeMask = writeMask
    return s
}

// wr：jboolean→int（JNI ABI 规范，§E2 :254）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomDssCreate")
public func pomDssCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ devH: Int64, _ cmp: Int32,
                         _ wr: Int32, _ stencilPacked: Int64) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            return failH(58, "pomDssCreate: bad dev \(devH)")
        }
        let d = MTLDepthStencilDescriptor()
        d.depthCompareFunction = MTLCompareFunction(rawValue: UInt(cmp)) ?? .always
        d.isDepthWriteEnabled = (wr != 0)
        if stencilPacked != 0 {
            d.frontFaceStencil = pomStencilDesc(stencilPacked & 0xFFFF,
                                                UInt32((stencilPacked >> 32) & 0xFF),
                                                UInt32((stencilPacked >> 40) & 0xFF))
            d.backFaceStencil = pomStencilDesc((stencilPacked >> 16) & 0xFFFF,
                                               UInt32((stencilPacked >> 48) & 0xFF),
                                               UInt32((stencilPacked >> 56) & 0xFF))
        }
        guard let dss = dev.makeDepthStencilState(descriptor: d) else {
            return failH(58, "pomDssCreate: makeDepthStencilState nil")
        }
        return pomRetain(dss)
    }
}

// MARK: - sampler state

// P1a 修订：签名补 int mip,float lodMin,float lodMax（R6.5.4/I-5：
// mipFilter + lodMinClamp/lodMaxClamp 可下发——方块图集 LINEAR_MIPMAP_LINEAR）
// P1e 修订：单 addr → sAddr/tAddr/rAddr 三独立槽（GL WRAP_S≠WRAP_T 不塌缩）。
// 参数序与 Java 声明对齐：(dev,min,mag,mip,sAddr,tAddr,rAddr,lodMin,lodMax)
// min/mag → MTLSamplerMinMagFilter raw（0=nearest 1=linear）；
// mip → MTLSamplerMipFilter（0=notMipmapped 1=nearest 2=linear）；
// sAddr/tAddr/rAddr → MTLSamplerAddressMode raw（各自独立下发）。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomSamplerCreate")
public func pomSamplerCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                             _ clazz: UnsafeMutableRawPointer?,
                             _ devH: Int64,
                             _ minF: Int32, _ magF: Int32, _ mip: Int32,
                             _ sAddr: Int32, _ tAddr: Int32, _ rAddr: Int32,
                             _ lodMin: Float, _ lodMax: Float,
                             _ aniso: Int32, _ cmpMode: Int32, _ cmpFunc: Int32) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            return failH(59, "pomSamplerCreate: bad dev \(devH)")
        }
        let d = MTLSamplerDescriptor()
        d.minFilter = MTLSamplerMinMagFilter(rawValue: UInt(minF)) ?? .linear
        d.magFilter = MTLSamplerMinMagFilter(rawValue: UInt(magF)) ?? .linear
        d.mipFilter = MTLSamplerMipFilter(rawValue: UInt(mip)) ?? .notMipmapped
        d.sAddressMode = MTLSamplerAddressMode(rawValue: UInt(sAddr)) ?? .clampToEdge
        d.tAddressMode = MTLSamplerAddressMode(rawValue: UInt(tAddr)) ?? .clampToEdge
        d.rAddressMode = MTLSamplerAddressMode(rawValue: UInt(rAddr)) ?? .clampToEdge
        d.lodMinClamp = lodMin
        d.lodMaxClamp = lodMax
        d.maxAnisotropy = max(1, min(16, Int(aniso)))
        // GL COMPARE_MODE≠NONE（REF_TO_TEX）→ MTL compareFunction；
        // =NONE→.never（sample() 忽略此字段，语义=不比较）。
        d.compareFunction = cmpMode != 0
            ? (MTLCompareFunction(rawValue: UInt(cmpFunc)) ?? .lessEqual) : .never
        guard let s = dev.makeSamplerState(descriptor: d) else {
            return failH(60, "pomSamplerCreate: makeSamplerState nil")
        }
        return pomRetain(s)
    }
}

// MARK: - fence（GPU 内排序；present pass waitForFence 消费方）

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomFenceCreate")
public func pomFenceCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                           _ clazz: UnsafeMutableRawPointer?,
                           _ devH: Int64) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            return failH(61, "pomFenceCreate: bad dev \(devH)")
        }
        guard let f = dev.makeFence() else {
            return failH(62, "pomFenceCreate: makeFence nil")
        }
        return pomRetain(f)
    }
}
