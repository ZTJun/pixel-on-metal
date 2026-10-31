// pixel-on-metal — JNI 导出（生产版）
// 基建见 pom.swift（句柄/错误槽/onMain/JNI 工具）。

import Cocoa
import Metal
import QuartzCore

// MARK: - device / queue / command buffer

// P2b/A5：Metal 调试层 env 注入——MTL 框架在首个 MTLCreateSystemDefaultDevice
// 时读 env，setenv 必须先于一切 device 创建；进程 env(POM_MTL_DEBUG) 与
// Java 侧 -Dpom.mtldebug（先调 pomEnableDebugEnv 再 pomCreateDevice）双通道。
var g_debugEnvRequested = false
var g_captureEnvRequested = false
private var g_debugEnvApplied = false

func pomApplyDebugEnv() {
    if g_debugEnvApplied { return }
    g_debugEnvApplied = true
    let envOn = getenv("POM_MTL_DEBUG").map { String(cString: $0) } ?? ""
    if g_debugEnvRequested || (envOn != "" && envOn != "0") {
        setenv("MTL_DEBUG_LAYER", "1", 1)
        setenv("MTL_SHADER_VALIDATION", "1", 1)
    }
    // A6：编程捕获需 MTL_CAPTURE_ENABLED 先于 device 创建置位——
    // 「Capture layer is not inserted」实证（P2b-cert-1）
    let capEnv = getenv("POM_MTL_CAPTURE").map { String(cString: $0) } ?? ""
    if g_captureEnvRequested || (capEnv != "" && capEnv != "0") {
        setenv("MTL_CAPTURE_ENABLED", "1", 1)
    }
    // A6-HUD：Metal 性能 HUD 叠加层（帧率/分辨率/帧时直读，免外部工具）
    let hudEnv = getenv("POM_MTL_HUD").map { String(cString: $0) } ?? ""
    if g_hudEnvRequested || (hudEnv != "" && hudEnv != "0") {
        setenv("MTL_HUD_ENABLED", "1", 1)
    }
}
private var g_hudEnvRequested = false

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomEnableHudEnv")
public func pomEnableHudEnv(_ env: UnsafeMutablePointer<JNIEnv?>?,
                            _ clazz: UnsafeMutableRawPointer?) {
    g_hudEnvRequested = true
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomEnableDebugEnv")
public func pomEnableDebugEnv(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?) {
    g_debugEnvRequested = true
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomEnableCaptureEnv")
public func pomEnableCaptureEnv(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                _ clazz: UnsafeMutableRawPointer?) {
    g_captureEnvRequested = true
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCreateDevice")
public func pomCreateDevice(_ env: UnsafeMutablePointer<JNIEnv?>?,
                            _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    autoreleasepool {
        pomApplyDebugEnv()
        guard let dev = MTLCreateSystemDefaultDevice() else {
            return failH(1, "MTLCreateSystemDefaultDevice returned nil")
        }
        return pomRetain(dev)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCreateQueue")
public func pomCreateQueue(_ env: UnsafeMutablePointer<JNIEnv?>?,
                           _ clazz: UnsafeMutableRawPointer?,
                           _ devH: Int64) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self),
              let q = dev.makeCommandQueue() else {
            return failH(2, "makeCommandQueue failed (dev=\(devH))")
        }
        q.label = "pom-queue"
        return pomRetain(q)
    }
}

private var g_cbSeq: Int64 = 0

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCmdBegin")
public func pomCmdBegin(_ env: UnsafeMutablePointer<JNIEnv?>?,
                        _ clazz: UnsafeMutableRawPointer?,
                        _ queueH: Int64) -> Int64 {
    autoreleasepool {
        guard let q = pomObj(queueH, as: MTLCommandQueue.self),
              let cb = q.makeCommandBuffer() else {
            return failH(3, "makeCommandBuffer failed (queue=\(queueH))")
        }
        g_cbSeq &+= 1
        cb.label = "pom-cb-\(g_cbSeq)" // A4：capture 可读性 + 完成追踪对账
        return pomRetain(cb)
    }
}

// A4：泛型 label 下发（rps/enc/texture/buffer 等 MTLResource 与 MTLCommandBuffer）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomSetLabel")
public func pomSetLabel(_ env: UnsafeMutablePointer<JNIEnv?>?,
                        _ clazz: UnsafeMutableRawPointer?,
                        _ h: Int64, _ sJ: OpaquePointer?) -> Int32 {
    autoreleasepool {
        guard let s = pomJString(env, sJ) else { return -1 }
        // selector 响应检查替代类型 cast——句柄真实对象无 setLabel:
        // （rps/dss/sampler/device 为只读）时返 -2 而非跨 JNI 抛 ObjC 异常。
        let sel = NSSelectorFromString("setLabel:")
        guard let o = pomObj(h, as: NSObject.self), o.responds(to: sel) else {
            return -2
        }
        _ = o.perform(sel, with: s)
        return 0
    }
}

// I-5 取证：CB error 完成时其注册的 present(drawable) 被静默丢弃——
// drawable 直接回池（nextDrawable 从不阻塞）但屏幕停在最后好帧，
// Java 侧 frame 计数照涨——「假活冻结」的唯一观测窗是完成回调。
private var g_cbErrCount: Int64 = 0
private var g_cbErrDesc = ""
private let g_cbErrLock = NSLock()
// A4：最近完成 cb 的 GPU 执行时长（ms）与耗时极值——HB 遥测面
private var g_lastGpuMs: Double = 0
private var g_maxGpuMs: Double = 0

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCmdCommit")
public func pomCmdCommit(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ cbH: Int64) {
    autoreleasepool {
        guard let cb = pomObj(cbH, as: MTLCommandBuffer.self) else {
            setError(4, "pomCmdCommit: bad cb handle \(cbH)")
            return
        }
        cb.addCompletedHandler { c in
            g_cbErrLock.lock()
            // GPUStartTime/EndTime：Apple Silicon 恒填充；error/0 时序下可能为 0
            let gs = c.gpuStartTime, ge = c.gpuEndTime
            if ge > gs && gs > 0 {
                let ms = (ge - gs) * 1000.0
                g_lastGpuMs = ms
                if ms > g_maxGpuMs { g_maxGpuMs = ms }
            }
            if c.status != .completed {
                g_cbErrCount &+= 1
                g_cbErrDesc = "status=\(c.status.rawValue) " +
                    (c.error.map { "err=\($0.localizedDescription)" } ?? "err=nil")
            }
            g_cbErrLock.unlock()
        }
        cb.commit()
        // commit 后 Java 侧句柄即失效：release 本模块持有的 retain
        pomReleaseHandle(cbH)
    }
}

// A4：返回 Double bitPattern（Java 侧 Double.longBitsToDouble 还原）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomLastGpuMs")
public func pomLastGpuMs(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    g_cbErrLock.lock(); defer { g_cbErrLock.unlock() }
    return Int64(bitPattern: g_lastGpuMs.bitPattern)
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomMaxGpuMs")
public func pomMaxGpuMs(_ env: UnsafeMutablePointer<JNIEnv?>?,
                        _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    g_cbErrLock.lock(); defer { g_cbErrLock.unlock() }
    return Int64(bitPattern: g_maxGpuMs.bitPattern)
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCbErr")
public func pomCbErr(_ env: UnsafeMutablePointer<JNIEnv?>?,
                     _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    g_cbErrCount
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCbErrDesc")
public func pomCbErrDesc(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?)
    -> UnsafeMutableRawPointer? {
    g_cbErrLock.lock()
    defer { g_cbErrLock.unlock() }
    return pomNewStringUTF(env, g_cbErrDesc)
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCmdStatus")
public func pomCmdStatus(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ cbH: Int64) -> Int32 {
    autoreleasepool {
        guard let cb = pomObj(cbH, as: MTLCommandBuffer.self) else { return -1 }
        return Int32(cb.status.rawValue)
    }
}

// MARK: - 完成追踪（P2/D27：MTLSharedEvent 单调帧值——RING 复用许可、
// Embeddium GlFence/帧围栏、staging 回收的共同前置；pom.sync=1 金标准慢路径）

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomEventCreate")
public func pomEventCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                           _ clazz: UnsafeMutableRawPointer?,
                           _ devH: Int64) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self),
              let evt = dev.makeSharedEvent() else {
            return failH(20, "pomEventCreate: makeSharedEvent failed (dev=\(devH))")
        }
        return pomRetain(evt)
    }
}

// 须在 commit 前调——encodeSignalEvent 编码进 cb 尾部，GPU 执行至此置位
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomEventSignal")
public func pomEventSignal(_ env: UnsafeMutablePointer<JNIEnv?>?,
                           _ clazz: UnsafeMutableRawPointer?,
                           _ cbH: Int64, _ evtH: Int64, _ value: Int64) {
    autoreleasepool {
        guard let cb = pomObj(cbH, as: MTLCommandBuffer.self),
              let evt = pomObj(evtH, as: MTLSharedEvent.self) else {
            setError(21, "pomEventSignal: bad cb/evt \(cbH)/\(evtH)")
            return
        }
        cb.encodeSignalEvent(evt, value: UInt64(bitPattern: value))
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomEventValue")
public func pomEventValue(_ env: UnsafeMutablePointer<JNIEnv?>?,
                          _ clazz: UnsafeMutableRawPointer?,
                          _ evtH: Int64) -> Int64 {
    autoreleasepool {
        guard let evt = pomObj(evtH, as: MTLSharedEvent.self) else { return 0 }
        return Int64(bitPattern: evt.signaledValue)
    }
}

// 返 1=已置位 / 0=超时（等价 glClientWaitSync 语义，可阻塞渲染线程）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomEventWait")
public func pomEventWait(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ evtH: Int64, _ value: Int64,
                         _ timeoutMs: Int64) -> Int32 {
    autoreleasepool {
        guard let evt = pomObj(evtH, as: MTLSharedEvent.self) else { return 0 }
        return evt.wait(untilSignaledValue: UInt64(bitPattern: value),
                        timeoutMS: UInt64(max(0, timeoutMs))) ? 1 : 0
    }
}

// MARK: - resources

// storage: 0=默认(shared)、1=private、2=memoryless（P2b/A3——
// 上传经 staging-blit 的纹理可 private；CPU replace 路径须 shared）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomTexCreate")
public func pomTexCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ devH: Int64,
                         _ fmt: Int32, _ w: Int32, _ h: Int32,
                         _ mipLevels: Int32, _ samples: Int32,
                         _ usage: Int32, _ storage: Int32) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            return failH(10, "pomTexCreate: bad dev \(devH)")
        }
        guard let pf = MTLPixelFormat(rawValue: UInt(fmt)) else {
            return failH(11, "pomTexCreate: bad pixelFormat \(fmt)")
        }
        let d = MTLTextureDescriptor()
        d.textureType = samples > 1 ? .type2DMultisample : .type2D
        d.pixelFormat = pf
        d.width = max(1, Int(w))
        d.height = max(1, Int(h))
        d.mipmapLevelCount = max(1, Int(mipLevels))
        d.sampleCount = max(1, Int(samples))
        d.usage = MTLTextureUsage(rawValue: UInt(usage))
        switch storage {
        case 1: d.storageMode = .private
        case 2: d.storageMode = .memoryless
        default: break // 0=shared（descriptor 默认；CPU replace 路径依赖）
        }
        guard let tex = dev.makeTexture(descriptor: d) else {
            return failH(12, "makeTexture failed \(w)x\(h) fmt=\(fmt) mip=\(mipLevels) smp=\(samples)")
        }
        let h = pomRetain(tex)
        pomDiagTrack(h, bytes: Int64(tex.allocatedSize), kind: 2)
        return h
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomTexUploadRegion")
public func pomTexUploadRegion(_ env: UnsafeMutablePointer<JNIEnv?>?,
                               _ clazz: UnsafeMutableRawPointer?,
                               _ texH: Int64,
                               _ level: Int32,
                               _ x: Int32, _ y: Int32, _ w: Int32, _ h: Int32,
                               _ ptr: Int64, _ stride: Int32) {
    autoreleasepool {
        guard let tex = pomObj(texH, as: MTLTexture.self) else {
            setError(13, "pomTexUploadRegion: bad tex \(texH)")
            return
        }
        guard ptr != 0, let src = UnsafeRawPointer(bitPattern: Int(ptr)) else {
            setError(14, "pomTexUploadRegion: null ptr")
            return
        }
        // A3：private/memoryless 纹理禁 CPU replace（ObjC 异常跨 JNI 不可捕——先拒）
        guard tex.storageMode != .private, tex.storageMode != .memoryless else {
            setError(15, "pomTexUploadRegion: storageMode=\(tex.storageMode.rawValue) not CPU-writable")
            return
        }
        let region = MTLRegionMake2D(Int(x), Int(y), Int(w), Int(h))
        tex.replace(region: region, mipmapLevel: Int(level),
                    withBytes: src, bytesPerRow: Int(stride))
    }
}

// P1a 修订（R6.5.4/I-9）：texture view + swizzle 四元组（luminance (l,l,l,1)/(l,l,l,a)）
// sw*：-1=保持原通道；其余取 MTLTextureSwizzle raw（zero=0 one=1 red=2 green=3 blue=4 alpha=5）
@inline(__always)
private func pomSwizzleComp(_ v: Int32, _ original: MTLTextureSwizzle) -> MTLTextureSwizzle {
    if v < 0 { return original }
    return MTLTextureSwizzle(rawValue: UInt8(v)) ?? original
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomTexCreateView")
public func pomTexCreateView(_ env: UnsafeMutablePointer<JNIEnv?>?,
                             _ clazz: UnsafeMutableRawPointer?,
                             _ texH: Int64, _ newFmt: Int32,
                             _ swR: Int32, _ swG: Int32,
                             _ swB: Int32, _ swA: Int32) -> Int64 {
    autoreleasepool {
        guard texH != 0, let tex = pomObj(texH, as: MTLTexture.self) else {
            return failH(18, "pomTexCreateView: bad tex \(texH)")
        }
        guard newFmt != 0, let pf = MTLPixelFormat(rawValue: UInt(newFmt)) else {
            return failH(19, "pomTexCreateView: bad fmt \(newFmt)")
        }
        let sw = MTLTextureSwizzleChannels(
            red: pomSwizzleComp(swR, .red),
            green: pomSwizzleComp(swG, .green),
            blue: pomSwizzleComp(swB, .blue),
            alpha: pomSwizzleComp(swA, .alpha))
        guard let view = tex.makeTextureView(pixelFormat: pf,
                                             textureType: tex.textureType,
                                             levels: 0..<tex.mipmapLevelCount,
                                             slices: 0..<tex.arrayLength,
                                             swizzle: sw) else {
            return failH(19, "pomTexCreateView: makeTextureView nil tex=\(texH) fmt=\(newFmt)")
        }
        return pomRetain(view)
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBufCreate")
public func pomBufCreate(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ devH: Int64,
                         _ size: Int64, _ options: Int32) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            return failH(15, "pomBufCreate: bad dev \(devH)")
        }
        guard size > 0 else {
            return failH(16, "pomBufCreate: size=\(size)")
        }
        guard let buf = dev.makeBuffer(length: Int(size),
                                       options: MTLResourceOptions(rawValue: UInt(options))) else {
            return failH(17, "makeBuffer failed size=\(size)")
        }
        let h = pomRetain(buf)
        pomDiagTrack(h, bytes: size, kind: 1)
        return h
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBufContents")
public func pomBufContents(_ env: UnsafeMutablePointer<JNIEnv?>?,
                           _ clazz: UnsafeMutableRawPointer?,
                           _ bufH: Int64) -> Int64 {
    autoreleasepool {
        guard let buf = pomObj(bufH, as: MTLBuffer.self) else { return 0 }
        return Int64(Int(bitPattern: buf.contents()))
    }
}

// P1a 修订：裸指针 → shared buf contents()+offset 上传路径（R6.5.1/§E2 :247）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomBufUpload")
public func pomBufUpload(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?,
                         _ bufH: Int64, _ ptr: Int64,
                         _ size: Int64, _ offset: Int64) {
    autoreleasepool {
        guard let buf = pomObj(bufH, as: MTLBuffer.self) else {
            setError(5, "pomBufUpload: bad buf \(bufH)")
            return
        }
        let len = Int64(buf.length)
        guard ptr != 0, let src = UnsafeRawPointer(bitPattern: Int(ptr)),
              offset >= 0, offset <= len, size >= 0, size <= len - offset,
              buf.storageMode != .private, buf.storageMode != .memoryless else {
            setError(6, "pomBufUpload: bad ptr/size/offset/storageMode " +
                        "(size=\(size) off=\(offset) len=\(len) mode=\(buf.storageMode.rawValue))")
            return
        }
        memcpy(buf.contents().advanced(by: Int(offset)), src, Int(size))
        // managed 模式 CPU 写后需 didModifyRange（Apple Silicon 上等同 shared，调用无害）
        if buf.storageMode == .managed {
            buf.didModifyRange(Int(offset)..<Int(offset + size))
        }
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomRelease")
public func pomRelease(_ env: UnsafeMutablePointer<JNIEnv?>?,
                       _ clazz: UnsafeMutableRawPointer?,
                       _ h: Int64) {
    autoreleasepool {
        pomReleaseHandle(h)
    }
}

// MARK: - 诊断：device 分配的 Metal 堆总量（Apple Silicon 统一内存下
// Metal buffer/texture 计入进程 footprint——内存形态探针 D33）

// P2-M4 分配归因查询：buf/tex 存活字节 + 句柄数（other=total-buf-tex 在 Java 侧算）
@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomDiagBufBytes")
public func pomDiagBufBytesFn(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    pomDiagLock.lock(); defer { pomDiagLock.unlock() }
    return pomDiagBufBytes
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomDiagTexBytes")
public func pomDiagTexBytesFn(_ env: UnsafeMutablePointer<JNIEnv?>?,
                              _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    pomDiagLock.lock(); defer { pomDiagLock.unlock() }
    return pomDiagTexBytes
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomDiagHandles")
public func pomDiagHandlesFn(_ env: UnsafeMutablePointer<JNIEnv?>?,
                             _ clazz: UnsafeMutableRawPointer?) -> Int64 {
    pomDiagLock.lock(); defer { pomDiagLock.unlock() }
    return pomDiagHandles
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomDeviceAllocatedSize")
public func pomDeviceAllocatedSize(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                   _ clazz: UnsafeMutableRawPointer?,
                                   _ devH: Int64) -> Int64 {
    autoreleasepool {
        guard let dev = pomObj(devH, as: MTLDevice.self) else { return -1 }
        return Int64(dev.currentAllocatedSize)
    }
}

// MARK: - A6 编程捕获（MTLCaptureManager → .gputrace，Xcode 直接打开复核）

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCaptureStart")
public func pomCaptureStart(_ env: UnsafeMutablePointer<JNIEnv?>?,
                            _ clazz: UnsafeMutableRawPointer?,
                            _ devH: Int64, _ pathJ: OpaquePointer?) -> Int32 {
    autoreleasepool {
        guard let path = pomJString(env, pathJ) else {
            setError(50, "pomCaptureStart: bad jstring"); return -1
        }
        guard let dev = pomObj(devH, as: MTLDevice.self) else {
            setError(51, "pomCaptureStart: bad dev \(devH)"); return -2
        }
        let desc = MTLCaptureDescriptor()
        desc.captureObject = dev
        desc.destination = .gpuTraceDocument
        desc.outputURL = URL(fileURLWithPath: path)
        do {
            try MTLCaptureManager.shared().startCapture(with: desc)
            return 0
        } catch {
            setError(52, "capture start: \(error.localizedDescription)")
            return -3
        }
    }
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomCaptureStop")
public func pomCaptureStop(_ env: UnsafeMutablePointer<JNIEnv?>?,
                           _ clazz: UnsafeMutableRawPointer?) -> Int32 {
    MTLCaptureManager.shared().stopCapture()
    return 0
}

// MARK: - error slot

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomLastError")
public func pomLastError(_ env: UnsafeMutablePointer<JNIEnv?>?,
                         _ clazz: UnsafeMutableRawPointer?) -> Int32 {
    takeErrorCode()
}

@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_pomLastErrorMessage")
public func pomLastErrorMessage(_ env: UnsafeMutablePointer<JNIEnv?>?,
                                _ clazz: UnsafeMutableRawPointer?) -> UnsafeMutableRawPointer? {
    pomNewStringUTF(env, takeErrorMessage())
}
