// pixel-on-metal — native 基建：句柄模型 / 线程局部错误槽 / 主线程兜底 / JNI 工具
// JNI 符号唯一口径：Java_com_pixelonmetal_bridge_PomBridge_<camelCase>（SPI_MAP §E2）
// 句柄：jlong = retain 的 ObjC 指针位；0 = null/失败；Java 持有 Java 释放（pomRelease）。

import Cocoa
import Metal
import QuartzCore

// MARK: - 句柄模型

@inline(__always)
func pomRetain<T: AnyObject>(_ o: T) -> Int64 {
    let h = Int64(Int(bitPattern: Unmanaged.passRetained(o).toOpaque()))
    pomDiagLock.lock()
    pomDiagHandles += 1
    pomDiagLock.unlock()
    return h
}

@inline(__always)
func pomObj<T: AnyObject>(_ h: Int64, as type: T.Type) -> T? {
    guard h != 0, let raw = UnsafeMutableRawPointer(bitPattern: Int(h)) else { return nil }
    return Unmanaged<T>.fromOpaque(raw).takeUnretainedValue()
}

func pomReleaseHandle(_ h: Int64) {
    guard h != 0, let raw = UnsafeMutableRawPointer(bitPattern: Int(h)) else { return }
    pomDiagLock.lock()
    pomDiagHandles -= 1
    if let rec = pomDiagBytes.removeValue(forKey: h) {
        // 桶低 8 位编码对象类（1=buf 2=tex），高位=字节数
        switch rec & 0xFF {
        case 1: pomDiagBufBytes -= rec >> 8
        case 2: pomDiagTexBytes -= rec >> 8
        default: break
        }
    }
    pomDiagLock.unlock()
    Unmanaged<AnyObject>.fromOpaque(raw).release()
}

// MARK: - 分配归因（P2-M4 注册者标记：加载尖峰的钱花在哪类对象）
// handle→(bytes<<8|kind) 表 + 桶计数；other = currentAllocatedSize - buf - tex
// = cb 保留/staging ring/view/内部对象等未注册内存。
let pomDiagLock = NSLock()
var pomDiagHandles: Int64 = 0
var pomDiagBytes: [Int64: Int64] = [:]
var pomDiagBufBytes: Int64 = 0
var pomDiagTexBytes: Int64 = 0

/// 登记某句柄的"拥有字节"归因；kind: 1=buf 2=tex
func pomDiagTrack(_ h: Int64, bytes: Int64, kind: Int64) {
    guard h != 0, bytes > 0 else { return }
    pomDiagLock.lock()
    pomDiagBytes[h] = (bytes << 8) | kind
    if kind == 1 { pomDiagBufBytes += bytes } else if kind == 2 { pomDiagTexBytes += bytes }
    pomDiagLock.unlock()
}

// MARK: - 线程局部错误槽（SPI_MAP §E5：ABI 返 0/-1 + 槽位细节，读后清零）

private let errCodeKey = "pom.err.code"
private let errMsgKey = "pom.err.msg"

func setError(_ code: Int32, _ msg: String) {
    let d = Thread.current.threadDictionary
    d[errCodeKey] = NSNumber(value: code)
    d[errMsgKey] = msg as NSString
}

func takeErrorCode() -> Int32 {
    let d = Thread.current.threadDictionary
    let c = (d[errCodeKey] as? NSNumber)?.int32Value ?? 0
    d.removeObject(forKey: errCodeKey)
    return c
}

func takeErrorMessage() -> String {
    let d = Thread.current.threadDictionary
    let m = (d[errMsgKey] as? String) ?? ""
    d.removeObject(forKey: errMsgKey)
    return m
}

func failH(_ code: Int32, _ msg: String) -> Int64 {
    setError(code, msg)
    return 0
}

// MARK: - 主线程兜底（图层/NSView 操作必须主线程）

func onMain<T>(_ work: () -> T) -> T {
    if Thread.isMainThread { return work() }
    return DispatchQueue.main.sync(execute: work)
}

// MARK: - JNI 工具

// jstring → Swift String（GetStringUTFChars/ReleaseStringUTFChars；P1a 新增供 lib/fn 工厂）
func pomJString(_ env: UnsafeMutablePointer<JNIEnv?>?, _ jstr: OpaquePointer?) -> String? {
    guard let env, let iface = env.pointee,
          let getChars = iface.pointee.GetStringUTFChars,
          let relChars = iface.pointee.ReleaseStringUTFChars,
          let jstr else { return nil }
    guard let c = getChars(env, jstr, nil) else { return nil }
    defer { relChars(env, jstr, c) }
    return String(cString: c)
}

func pomNewStringUTF(_ env: UnsafeMutablePointer<JNIEnv?>?,
                     _ s: String) -> UnsafeMutableRawPointer? {
    guard let env, let iface = env.pointee else { return nil }
    return s.withCString { cstr in
        guard let fn = iface.pointee.NewStringUTF else { return nil }
        return UnsafeMutableRawPointer(fn(env, cstr))
    }
}
