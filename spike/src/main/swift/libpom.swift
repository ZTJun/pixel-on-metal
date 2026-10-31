// pixel-on-metal spike — JNI 侧 Swift 实现（v2，按 zink/kosmickrisp 实战修正）
// 要点：图层操作必须在主线程；drawableSize 须显式设置（首个 layout pass 前为空）。

import Cocoa
import Metal
import QuartzCore

private typealias GlfwGetCocoaWindowFn = @convention(c) (UnsafeMutableRawPointer?) -> UnsafeMutableRawPointer?
private var glfwGetCocoaWindow: GlfwGetCocoaWindowFn? = {
    guard let sym = dlsym(dlopen(nil, RTLD_LAZY), "glfwGetCocoaWindow") else { return nil }
    return unsafeBitCast(sym, to: GlfwGetCocoaWindowFn.self)
}()

private let lock = NSLock()
private var retainedLayers: [UnsafeMutableRawPointer: CAMetalLayer] = [:]
private var retainedDevices: [UnsafeMutableRawPointer: MTLDevice] = [:]

private func onMain<T>(_ work: () -> T) -> T {
    if Thread.isMainThread { return work() }
    return DispatchQueue.main.sync(execute: work)
}

@_cdecl("Java_com_pixelonmetal_PomBridge_nativeGlfwCocoaWindow")
public func nativeGlfwCocoaWindow(_ env: UnsafeMutableRawPointer?,
                                  _ clazz: UnsafeMutableRawPointer?,
                                  _ glfwWindow: Int64) -> Int64 {
    guard glfwWindow != 0 else { return 0 }
    guard let raw = UnsafeMutableRawPointer(bitPattern: Int(glfwWindow)) else { return 0 }
    guard let fn = glfwGetCocoaWindow else { return 0 }
    var out: UnsafeMutableRawPointer? = nil
    onMain { out = fn(raw) }
    guard let nsWindow = out else { return 0 }
    return Int64(Int(bitPattern: nsWindow))
}

@_cdecl("Java_com_pixelonmetal_PomBridge_nativeAttachMetalLayer")
public func nativeAttachMetalLayer(_ env: UnsafeMutableRawPointer?,
                                   _ clazz: UnsafeMutableRawPointer?,
                                   _ nsWindowPtr: Int64) -> Int64 {
    guard let raw = UnsafeMutableRawPointer(bitPattern: Int(nsWindowPtr)) else { return 0 }
    var layerKey: UnsafeMutableRawPointer? = nil
    onMain {
        let window = Unmanaged<NSWindow>.fromOpaque(raw).takeUnretainedValue()
        guard let view = window.contentView,
              let device = MTLCreateSystemDefaultDevice() else { return }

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
        layer.autoresizingMask = [.layerWidthSizable, .layerHeightSizable]

        view.wantsLayer = true
        view.layer = layer

        let key = UnsafeMutableRawPointer(Unmanaged.passRetained(layer).toOpaque())
        lock.lock()
        retainedLayers[key] = layer
        retainedDevices[key] = device
        lock.unlock()
        layerKey = key
    }
    guard let key = layerKey else { return 0 }
    return Int64(Int(bitPattern: key))
}

@_cdecl("Java_com_pixelonmetal_PomBridge_nativePresentSolid")
public func nativePresentSolid(_ env: UnsafeMutableRawPointer?,
                               _ clazz: UnsafeMutableRawPointer?,
                               _ layerPtr: Int64,
                               _ r: Float, _ g: Float, _ b: Float) {
    guard let raw = UnsafeMutableRawPointer(bitPattern: Int(layerPtr)) else { return }
    lock.lock()
    let layer = retainedLayers[raw]
    let device = retainedDevices[raw]
    lock.unlock()
    guard let layer, let device else { return }

    autoreleasepool {
        guard let drawable = layer.nextDrawable() else { return }
        let queue = device.makeCommandQueue()
        guard let cmd = queue?.makeCommandBuffer() else { return }
        let desc = MTLRenderPassDescriptor()
        desc.colorAttachments[0].texture = drawable.texture
        desc.colorAttachments[0].loadAction = .clear
        desc.colorAttachments[0].storeAction = .store
        desc.colorAttachments[0].clearColor = MTLClearColor(
            red: Double(r), green: Double(g), blue: Double(b), alpha: 1.0)
        guard let enc = cmd.makeRenderCommandEncoder(descriptor: desc) else { return }
        enc.endEncoding()
        cmd.present(drawable)
        cmd.commit()
    }
}
