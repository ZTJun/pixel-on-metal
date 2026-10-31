# 决策记录 — pixel-on-metal

> 2026-10-26 Session 1。每条含选项、选择与理由。变更须注明日期与新理由。

## D1. 渲染路径 —— 先 spike 再定

**选择**：先做最小 spike（Forge mod + 窗口注入 + Metal 呈现纯色帧），
验证「native 桥 + CAMetalLayer 生命周期 + facade 替换通路」可行后，再正式决定
A（原生 Metal 全替换）/ B（Vulkan→Metal 翻译栈）。

**理由**：A/B 工程量差一个数量级；spike 用最便宜的方式证伪最大风险
（JNI 桥、GLFW→CAMetalLayer、Forge mixin 挂载点）。

## D2. Java/Forge 基线 —— 留 Java 17 + JNI 桥

**选择**：整合包继续跑 Java 17；native 桥采用 MetalUniversal 形态的
Swift 扁平 C ABI（`libpom.dylib`），Java 侧用 JNI 绑定（备选 JNA）。
不升级 Forge/JVM。

**理由**：437 个 mod 的 Java 版本兼容性不动就是最大兼容保障；Swift C ABI
本身语言无关，JNI/JNA/FFM 三种上层任选，改动只发生在桥边界。
代价：metal-jvm/com.prisma.mtl 的 FFM 层不能直接用，需按同名语义
写 JNI 薄层（CI：swiftc 产 dylib + javac -h 产头文件）。

## D3. Embeddium/Oculus —— 为 Embeddium 写 Metal 后端

**选择**：路径 A 落地时，为 Embeddium 0.3.x 提供 Metal 后端
（替换其 GLRenderDevice/chunk pipeline），Oculus 同思路处置。

**理由**：保留整合包默认渲染优化栈；两个渲染器是 ATM9 体验的一部分。
风险：工作量最大；分期——先 vanilla Metal 跑通，再 Embeddium 后端。

## 过程要求（用户指定，作为长期约定）

1. **批量扫描**：早期用脚本批量解包全部 mod jar，提取 `org.lwjgl.*` 等
   直调面 → mod GL 直调面扫描台账作为兼容矩阵基线；接口层变动后回归此表。
2. **源码参照**：Embeddium / Oculus(mekalus) / Flywheel 等复杂渲染 mod 以
   vendor/ 浅克隆源码做调用面分析。
3. **归档**：版本死锁与运行环境基线已写入仓库版本约束速查，
   每次版本决策复读。
