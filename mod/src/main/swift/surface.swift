// pixel-on-metal — 呈现层：CAMetalLayer 生命周期 + present/readback/dump/watermark
// 线程：attach/configure/displaySync 必须主线程（onMain 兜底）。

import Cocoa
import Metal
import QuartzCore

private typealias GlfwGetCocoaWindowFn = @convention(c) (UnsafeMutableRawPointer?) -> UnsafeMutableRawPointer?
private let glfwGetCocoaWindow: GlfwGetCocoaWindowFn? = {
    guard let sym = dlsym(dlopen(nil, RTLD_LAZY), "glfwGetCocoaWindow") else { return nil }
    return unsafeBitCast(sym, to: GlfwGetCocoaWindowFn.self)
}()
private let glfwGetNSGLContext: GlfwGetCocoaWindowFn? = {
    guard let sym = dlsym(dlopen(nil, RTLD_LAZY), "glfwGetNSGLContext") else { return nil }
    return unsafeBitCast(sym, to: GlfwGetCocoaWindowFn.self)
}()

// MARK: - present pipeline（fullscreen texquad + solid quad，按 device 缓存）

private struct PresentPipes {
    let texQuad: MTLRenderPipelineState
    let solidQuad: MTLRenderPipelineState
    let sampler: MTLSamplerState
}

private let presentMsl = """
#include <metal_stdlib>
using namespace metal;
struct VOut { float4 pos [[position]]; float2 uv; };
// P1c 修正：uv.y 不再取 1-p.y。FLIP_VERTEX_Y（PomShaderChain:220）下游戏内容
// 以 GL 布局存储——srcTex 行号 = GL 底左 y，场景顶部在高行号（v≈1）；
// drawable 顶（pos.y=+1）须采 v=1（上游 MetallumNative.swift:120-124 同约定：
// 其 pos=(-1,1),(3,1),(-1,-3) + uv=(0,1),(2,1),(0,-1)，等价映射 top→v=1）。
// 旧值 1-p.y 使 top→v=0，画面上下颠倒（P0 验收仅纯色+dump，朝向不可见）。
vertex VOut pomTexVS(uint vid [[vertex_id]]) {
    float2 p = float2((vid << 1) & 2, vid & 2);
    VOut o; o.pos = float4(p.x * 2.0 - 1.0, p.y * 2.0 - 1.0, 0, 1);
    o.uv = float2(p.x, p.y);
    return o;
}
fragment float4 pomTexFS(VOut in [[stage_in]],
                         texture2d<float> t [[texture(0)]],
                         sampler s [[sampler(0)]]) {
    return t.sample(s, in.uv);
}
vertex VOut pomSolidVS(uint vid [[vertex_id]],
                       constant float4* rect [[buffer(0)]]) {
    float2 u = float2(vid & 1, vid >> 1);
    VOut o;
    o.pos = float4(rect->x + u.x * rect->z, rect->y + u.y * rect->w, 0, 1);
    o.uv = u;
    return o;
}
fragment float4 pomSolidFS(VOut in [[stage_in]],
                           constant float4* col [[buffer(0)]]) {
    return *col;
}
"""

private var presentPipes: [Int: PresentPipes] = [:]
private var watermarkOn = false
// P1c 诊断：最近一帧 present 的 drawable 纹理（dump 通道的 ground truth）。
// 强引用保活到下一次 present 覆盖；dump 窗口在 commit 与下帧之间，
// drawable 已 present 但纹理内容=本帧渲染结果。maximumDrawableCount=3 下
// 额外占 1 个不影响流转。
private var lastDrawableTex: MTLTexture?

private func pipesFor(_ dev: MTLDevice) -> PresentPipes? {
    let key = Int(bitPattern: Unmanaged.passUnretained(dev).toOpaque())
    if let p = presentPipes[key] { return p }
    guard let lib = try? dev.makeLibrary(source: presentMsl, options: nil),
          let vf = lib.makeFunction(name: "pomTexVS"),
          let ff = lib.makeFunction(name: "pomTexFS"),
          let svf = lib.makeFunction(name: "pomSolidVS"),
          let sff = lib.makeFunction(name: "pomSolidFS") else { return nil }
    let d = MTLRenderPipelineDescriptor()
    d.vertexFunction = vf
    d.fragmentFunction = ff
    d.colorAttachments[0].pixelFormat = .bgra8Unorm
    let sd = MTLRenderPipelineDescriptor()
    sd.vertexFunction = svf
    sd.fragmentFunction = sff
    sd.colorAttachments[0].pixelFormat = .bgra8Unorm
    guard let tp = try? dev.makeRenderPipelineState(descriptor: d),
          let sp = try? dev.makeRenderPipelineState(descriptor: sd) else { return nil }
    let sampDesc = MTLSamplerDescriptor()
    sampDesc.minFilter = .linear
    sampDesc.magFilter = .linear
    sampDesc.sAddressMode = .clampToEdge
    sampDesc.tAddressMode = .clampToEdge
    guard let sampler = dev.makeSamplerState(descriptor: sampDesc) else { return nil }
    let p = PresentPipes(texQuad: tp, solidQuad: sp, sampler: sampler)
    presentPipes[key] = p
    return p
}

// MARK: - layer 生命周期

// mode: 0=替换 view.layer（Metal-only，GL 已死时用）；1=addSublayer（GL 共存期）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomAttachLayer")
public func pomAttachLayer(_ env: UnsafeMutablePointer<JNIEnv?>?,
                           _ clazz: UnsafeMutableRawPointer?,
                           _ glfwWindow: Int64, _ mode: Int32) -> Int64 {
    autoreleasepool {
        var key: UnsafeMutableRawPointer? = nil
        var err: (Int32, String)? = nil
        onMain {
            guard glfwWindow != 0,
                  let raw = UnsafeMutableRawPointer(bitPattern: Int(glfwWindow)),
                  let fn = glfwGetCocoaWindow else {
                err = (20, "pomAttachLayer: no glfwGetCocoaWindow / bad window")
                return
            }
            guard let nsWinPtr = fn(raw) else {
                err = (21, "pomAttachLayer: glfwGetCocoaWindow returned nil")
                return
            }
            let window = Unmanaged<NSWindow>.fromOpaque(nsWinPtr).takeUnretainedValue()
            pomApplyDebugEnv() // A5：attach 路径也可能首触 device——env 注入须在最前
            guard let view = window.contentView,
                  let device = MTLCreateSystemDefaultDevice() else {
                err = (22, "pomAttachLayer: no contentView/device")
                return
            }
            let layer = CAMetalLayer()
            layer.device = device
            layer.pixelFormat = .bgra8Unorm
            layer.framebufferOnly = false
            layer.isOpaque = true
            let scale = window.backingScaleFactor
            layer.contentsScale = scale
            layer.frame = view.bounds
            layer.drawableSize = CGSize(width: view.bounds.width * scale,
                                        height: view.bounds.height * scale)
            layer.maximumDrawableCount = 3
            // P1a 修订（R7/I-3）：禁 nextDrawable 1s 超时丢帧——attach 时一次性设置
            layer.allowsNextDrawableTimeout = false
            layer.autoresizingMask = [.layerWidthSizable, .layerHeightSizable]
            view.wantsLayer = true
            if mode == 0 {
                view.layer = layer
            } else {
                if view.layer == nil { view.layer = CALayer() }
                view.layer!.addSublayer(layer)
            }
            // I-6：fmlearlydisplay 交接后 repaintTick=renderThreadFunc 仍被
            // periodicTick 驱动 → 真实 glfwSwapBuffers→flushBuffer 把 GL surface
            // 顶到视图最前，CAMetalLayer 呈现被压在底下（屏幕定格最后 GL 帧）。
            // 解绑该窗口 NSGL ctx 的 drawable——flushBuffer 从此 no-op，GL 绘制
            // 只进它自己的 FBO（ForgeLoadingOverlay 取纹理不受影响）。双保险：
            // window 自带 ctx + 当前线程 current ctx（两条都可能压图层）。
            if let nsglFn = glfwGetNSGLContext,
               let ctxPtr = nsglFn(raw) {
                let winCtx = Unmanaged<NSOpenGLContext>.fromOpaque(ctxPtr).takeUnretainedValue()
                if winCtx.view === view { winCtx.view = nil }
            }
            if let cur = NSOpenGLContext.current, cur.view === view {
                cur.view = nil
            }
            key = UnsafeMutableRawPointer(Unmanaged.passRetained(layer).toOpaque())
        }
        // 错误槽写回调用线程（onMain 内写主线程槽，渲染线程 pomLastError 读不到）
        if let err { setError(err.0, err.1); return 0 }
        guard let key else { return 0 }
        return Int64(Int(bitPattern: key))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomConfigureLayer")
public func pomConfigureLayer(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?,
                              _ layerH: Int64,
                              _ w: Double, _ h: Double, _ presentMode: Int32) {
    autoreleasepool {
        guard let layer = pomObj(layerH, as: CAMetalLayer.self) else {
            setError(23, "pomConfigureLayer: bad layer \(layerH)")
            return
        }
        onMain {
            layer.drawableSize = CGSize(width: w, height: h)
            layer.displaySyncEnabled = (presentMode == 0)
            layer.presentsWithTransaction = false
        }
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomLayerSetDisplaySync")
public func pomLayerSetDisplaySync(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                   _ clazz: UnsafeMutableRawPointer?,
                                   _ layerH: Int64, _ on: Int32) {
    autoreleasepool {
        guard let layer = pomObj(layerH, as: CAMetalLayer.self) else { return }
        onMain { layer.displaySyncEnabled = (on != 0) }
    }
}

// 色域选择（-Dpom.colorspace）：0=nil（按像素格式推 sRGB，现状默认）；
// 1=显式 sRGB（色度正确）；2=DisplayP3（复现 vanilla GL 在 P3 屏上的过饱和观感）。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomLayerSetColorSpace")
public func pomLayerSetColorSpace(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                  _ clazz: UnsafeMutableRawPointer?,
                                  _ layerH: Int64, _ which: Int32) {
    autoreleasepool {
        guard let layer = pomObj(layerH, as: CAMetalLayer.self) else { return }
        let cs: CGColorSpace?
        switch which {
        case 1: cs = CGColorSpace(name: CGColorSpace.sRGB)
        case 2: cs = CGColorSpace(name: CGColorSpace.displayP3)
        default: cs = nil
        }
        onMain { layer.colorspace = cs }
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomSetWatermark")
public func pomSetWatermark(_ env: UnsafeMutablePointer<JNIEnv?>?,
                            _ clazz: UnsafeMutableRawPointer?,
                            _ on: Int32) {
    watermarkOn = (on != 0)
}

// MARK: - present

private var drawableWaitNs: Int64 = 0

/** Java 侧读取 nextDrawable 累计等待 ns（pres 分解——PomHot "dWait"）。 */
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomDrawableWaitNs")
public func pomDrawableWaitNs(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    drawableWaitNs
}

// A7：minDurSec>0 → present:afterMinimumDuration:（vanilla limitDisplayFPS
// 的最小帧时长在 Metal 侧的等价物）；0=立即 present（原语义）。
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomPresent")
public func pomPresent(_ env: UnsafeMutablePointer<JNIEnv?>?,
                       _ clazz: UnsafeMutableRawPointer?,
                       _ cbH: Int64, _ layerH: Int64,
                       _ srcTexH: Int64, _ fenceH: Int64,
                       _ minDurSec: Double) {
    autoreleasepool {
        guard let cb = pomObj(cbH, as: MTLCommandBuffer.self),
              let layer = pomObj(layerH, as: CAMetalLayer.self) else {
            setError(24, "pomPresent: bad cb/layer")
            return
        }
        guard let srcTex = pomObj(srcTexH, as: MTLTexture.self) else {
            setError(25, "pomPresent: bad srcTex \(srcTexH)")
            return
        }
        guard let device = layer.device, let pipes = pipesFor(device) else {
            setError(26, "pomPresent: no pipelines for device")
            return
        }
        // 水印画进 srcTex 右上角（32×32px）而非 drawable——
        // dump(srcTex) 与屏幕 blit 同时可见，一处两处生效
        if watermarkOn {
            let wrpd = MTLRenderPassDescriptor()
            wrpd.colorAttachments[0].texture = srcTex
            wrpd.colorAttachments[0].loadAction = .load
            wrpd.colorAttachments[0].storeAction = .store
            if let wre = cb.makeRenderCommandEncoder(descriptor: wrpd) {
                wre.setRenderPipelineState(pipes.solidQuad)
                let W = Float(srcTex.width), H = Float(srcTex.height)
                var rect = SIMD4<Float>(1 - 64 / W, 1 - 64 / H, 64 / W, 64 / H)
                var col = SIMD4<Float>(0.0, 1.0, 0.6, 1.0)
                wre.setVertexBytes(&rect, length: MemoryLayout<SIMD4<Float>>.stride, index: 0)
                wre.setFragmentBytes(&col, length: MemoryLayout<SIMD4<Float>>.stride, index: 0)
                wre.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
                wre.endEncoding()
            }
        }
        // dWait 分解埋点：nextDrawable 是 swap-chain 背压点（3 槽全在飞
        // → 阻塞至 vsync 释放）——pres 总时长里「等待 vs 真编码」靠它分。
        let d0 = DispatchTime.now()
        guard let drawable = layer.nextDrawable() else {
            setError(27, "pomPresent: nextDrawable nil")
            return
        }
        drawableWaitNs &+= Int64(DispatchTime.now().uptimeNanoseconds - d0.uptimeNanoseconds)
        let rpd = MTLRenderPassDescriptor()
        rpd.colorAttachments[0].texture = drawable.texture
        rpd.colorAttachments[0].loadAction = .dontCare
        rpd.colorAttachments[0].storeAction = .store
        guard let rpe = cb.makeRenderCommandEncoder(descriptor: rpd) else {
            setError(28, "pomPresent: makeRenderCommandEncoder nil")
            return
        }
        // P1a 修订（I-10）：fence!=0 → present pass 对 fence waitForFence(before:.fragment)
        // ——上游 MetalUniversal MetallumNative.swift:1535 同构；MTLFence 句柄按 E1 模型
        if fenceH != 0 {
            guard let fence = pomObj(fenceH, as: MTLFence.self) else {
                rpe.endEncoding()
                setError(29, "pomPresent: bad fence \(fenceH)")
                return
            }
            rpe.waitForFence(fence, before: .fragment)
        }
        rpe.setRenderPipelineState(pipes.texQuad)
        rpe.setFragmentTexture(srcTex, index: 0)
        rpe.setFragmentSamplerState(pipes.sampler, index: 0)
        rpe.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: 3)
        rpe.endEncoding()
        if minDurSec > 0 {
            cb.present(drawable, afterMinimumDuration: minDurSec)
        } else {
            cb.present(drawable)
        }
        lastDrawableTex = drawable.texture
    }
}

// P1c 诊断：最近 present drawable 纹理句柄（Java 侧 pomDebugDumpTex 复用通道读它）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomLastDrawableTex")
public func pomLastDrawableTex(_ env: UnsafeMutablePointer<JNIEnv?>?,
                               _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    autoreleasepool {
        guard let t = lastDrawableTex else { return 0 }
        return pomRetain(t)
    }
}

// MARK: - readback / dump（自检通道）

private func bppFor(_ pf: MTLPixelFormat) -> Int {
    switch pf {
    case .r8Unorm, .r8Unorm_srgb, .r8Uint, .r8Sint: return 1
    case .rg8Unorm, .rg8Unorm_srgb, .r16Float, .rg8Uint, .rg8Sint: return 2
    case .rgba8Unorm, .rgba8Unorm_srgb, .bgra8Unorm, .bgra8Unorm_srgb,
         .rgb10a2Unorm, .depth32Float, .r32Float, .rgba8Uint, .rgba8Sint: return 4
    case .rg16Float: return 4
    case .rgba16Float: return 8
    case .rgba32Float: return 16
    default: return -1
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomTexReadback")
public func pomTexReadback(_ env: UnsafeMutablePointer<JNIEnv?>?,
                           _ clazz: UnsafeMutableRawPointer?,
                           _ queueH: Int64, _ texH: Int64, _ level: Int32) -> Int64 {
    autoreleasepool {
        guard let tex = pomObj(texH, as: MTLTexture.self) else {
            return failH(30, "pomTexReadback: bad tex \(texH)")
        }
        guard let q = pomObj(queueH, as: MTLCommandQueue.self) else {
            return failH(31, "pomTexReadback: bad queue \(queueH)")
        }
        let w = max(1, tex.width >> Int(level))
        let h = max(1, tex.height >> Int(level))
        let bpp = bppFor(tex.pixelFormat)
        guard bpp > 0 else {
            return failH(31, "pomTexReadback: unsupported fmt \(tex.pixelFormat.rawValue)")
        }
        let rowBytes = (w * bpp + 63) & ~63
        guard let buf = tex.device.makeBuffer(length: rowBytes * h,
                                              options: .storageModeShared),
              let cb = q.makeCommandBuffer(),
              let blit = cb.makeBlitCommandEncoder() else {
            return failH(32, "pomTexReadback: alloc failed")
        }
        blit.copy(from: tex, sourceSlice: 0, sourceLevel: Int(level),
                  sourceOrigin: MTLOrigin(x: 0, y: 0, z: 0),
                  sourceSize: MTLSize(width: w, height: h, depth: 1),
                  to: buf, destinationOffset: 0,
                  destinationBytesPerRow: rowBytes,
                  destinationBytesPerImage: rowBytes * h)
        blit.endEncoding()
        cb.commit()
        cb.waitUntilCompleted()
        return pomRetain(buf)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomDebugDumpTex")
public func pomDebugDumpTex(_ env: UnsafeMutablePointer<JNIEnv?>?,
                            _ clazz: UnsafeMutableRawPointer?,
                            _ queueH: Int64, _ texH: Int64, _ pathJ: OpaquePointer?) -> Int32 {
    autoreleasepool {
        guard let env, let iface = env.pointee,
              let getChars = iface.pointee.GetStringUTFChars,
              let relChars = iface.pointee.ReleaseStringUTFChars,
              let jstr = pathJ else {
            setError(33, "pomDebugDumpTex: env/jstring fail")
            return -1
        }
        guard let cpath = getChars(env, jstr, nil) else { return -2 }
        let path = String(cString: cpath)
        relChars(env, jstr, cpath)

        guard let tex = pomObj(texH, as: MTLTexture.self) else {
            setError(34, "pomDebugDumpTex: bad tex \(texH)")
            return -3
        }
        let w = tex.width, h = tex.height
        let bpp = bppFor(tex.pixelFormat)
        guard bpp == 4 else {
            setError(35, "pomDebugDumpTex: fmt \(tex.pixelFormat.rawValue) unsupported")
            return -4
        }
        let rowBytes = (w * bpp + 63) & ~63
        guard let q = pomObj(queueH, as: MTLCommandQueue.self),
              let buf = tex.device.makeBuffer(length: rowBytes * h,
                                              options: .storageModeShared),
              let cb = q.makeCommandBuffer(),
              let blit = cb.makeBlitCommandEncoder() else {
            setError(36, "pomDebugDumpTex: alloc failed")
            return -5
        }
        blit.copy(from: tex, sourceSlice: 0, sourceLevel: 0,
                  sourceOrigin: MTLOrigin(x: 0, y: 0, z: 0),
                  sourceSize: MTLSize(width: w, height: h, depth: 1),
                  to: buf, destinationOffset: 0,
                  destinationBytesPerRow: rowBytes,
                  destinationBytesPerImage: rowBytes * h)
        blit.endEncoding()
        cb.commit()
        cb.waitUntilCompleted()

        // 诊断通道修正：blitToScreen 沿用 vanilla colorMask(1,1,1,0) 禁写 alpha
        // → 纹理 RGB 有内容而 alpha=0 → premultiplied PNG 解码把 RGB 乘没（假黑屏）。
        // dump 是诊断通道，把 alpha 强制 0xFF 再编码，只反映 RGB。
        let px = buf.contents().assumingMemoryBound(to: UInt8.self)
        for i in 0 ..< w * h { px[i * 4 + 3] = 0xFF }

        let info: CGBitmapInfo
        switch tex.pixelFormat {
        case .bgra8Unorm, .bgra8Unorm_srgb:
            info = CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedFirst.rawValue)
                .union(.byteOrder32Little)
        default: // rgba8Unorm / rgba8Unorm_srgb / 其他 4bpp 按 RGBA 处理
            info = CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue)
                .union(.byteOrder32Big)
        }
        let data = Data(bytes: buf.contents(), count: rowBytes * h)
        guard let provider = CGDataProvider(data: data as CFData),
              let img = CGImage(width: w, height: h,
                                bitsPerComponent: 8, bitsPerPixel: 32,
                                bytesPerRow: rowBytes,
                                space: CGColorSpaceCreateDeviceRGB(),
                                bitmapInfo: info,
                                provider: provider,
                                decode: nil, shouldInterpolate: false,
                                intent: .defaultIntent) else {
            setError(37, "pomDebugDumpTex: CGImage failed")
            return -6
        }
        let rep = NSBitmapImageRep(cgImage: img)
        guard let png = rep.representation(using: .png, properties: [:]) else {
            setError(38, "pomDebugDumpTex: png encode failed")
            return -7
        }
        do {
            try png.write(to: URL(fileURLWithPath: path))
            return 0
        } catch {
            setError(39, "pomDebugDumpTex: write failed \(error.localizedDescription)")
            return -8
        }
    }
}
