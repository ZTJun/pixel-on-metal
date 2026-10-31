# 架构与结构性便利 — pixel-on-metal

> 本文回答两个问题：① 上游 Metal 后端项目的结构是什么样；② 在 MC 1.20.1 +
> Forge 环境下做 OGL→Metal 移植，结构上哪些东西"便宜"、哪些东西"贵"。

## 1. 上游架构（MC 26.x / RenderPearl 时代）

### 1.1 分层

```
┌─ 游戏前端（RenderPearl，vanilla 自带）─────────────────────────┐
│  PreferredGraphicsApi.getBackendsToTry() → GpuBackend[]        │
│  FrontendGpuDevice —— 游戏统一的"逻辑设备"（pipeline/资源/帧）     │
└──────────────┬───────────────────────────────────────────────┘
               │  SPI（每后端各实现一套）
┌──────────────▼───────────────────────────────────────────────┐
│  GpuBackend        工厂：getName/loadLibrary/createWindow/      │
│                    createDevice                                │
│  GpuDeviceBackend  资源工厂：create{Surface,CommandEncoder,      │
│                    Sampler,Texture,TextureView,Buffer,         │
│                    TimestampQueryPool}, compilePipeline         │
│  GpuSurfaceBackend configure/acquireNextTexture/               │
│                    blitFromTexture/present/supportedPresentModes│
│  CommandEncoderBackend  拷贝/清屏/render pass 生成/submit      │
│  RenderPassBackend     draw/bind/push constants/scissor        │
│  BackendRenderPipeline 已编译管线对象（CreateInfo→Pending）      │
└──────────────┬───────────────────────────────────────────────┘
               │
┌──────────────▼───────────────────────────────────────────────┐
│  Native 层（三种已验证形态，任选其一即可）                        │
│  a) metal-jvm：FFM→ObjC（MTL* 对象包装，520 类）                │
│  b) com.prisma.mtl/objc：同思路 vendor 进 mod 源码               │
│  c) Swift 扁平 C ABI（@_cdecl metallum_*）+ FFM downcall         │
│     + 27 个 MTL* 枚举/句柄类                                    │
└──────────────┬───────────────────────────────────────────────┘
               ▼
        Metal.framework / CAMetalLayer / MetalFX
```

### 1.2 metallum 的类地图（render/ 20 类 → 职能分组）

| 组 | 类 | 职能 |
|---|---|---|
| 入口 | `MetalBackend` `MetalDevice` `MetalSurface` | SPI 三件套：窗口/设备/呈现面 |
| 执行 | `MetalCommandEncoder` `MetalRenderPass` | 命令编码、draw、资源绑定、3-slot in-flight + semaphore |
| 资源 | `MetalGpuBuffer` `MetalGpuTexture` `MetalGpuTextureView` `MetalGpuSampler` `MetalTransientMemory` | 分配/映射/视图/复用 |
| 管线 | `MetalCompiledRenderPipeline` `MetalCrossShaderCompiler` `ResourceBindings` `MetalConversions` | SPIR-V→MSL、状态缓存、格式映射 |
| 生命周期 | `MetalDestructionQueue` `MetalFence` `MetalGpuQueryPool` `Stats` `MetalUtilities` | 延迟销毁、同步、统计、内置 MSL（present/clear） |

### 1.3 两种 native 桥形态（可复用资产）

**形态 A — metal-jvm / com.prisma.mtl（FFM→ObjC，零 native 编译）**
- `libobjc.A.dylib` 的 `objc_msgSend` 经 FFM downcall；ObjC 对象即 `MemorySegment`。
- 优点：无 dylib 构建链、纯 Java；缺点：要求 Java ≥22（FFM 转正）/上游实际要 25；
  ObjC block 回调需专门包装（`ObjCBlock`）。

**形态 B — Swift 扁平 C ABI（MetalUniversal 方案，FFM→C 函数）**
- `MetallumNative.swift`（~1.7k 行）→ `libmetallum.dylib`；~70 个 `metallum_*` C 导出。
- ObjC 对象按 `UnsafeMutableRawPointer` 过 ABI；`Unmanaged.retain/release` 手动计数；
  状态（管线缓存/呈现/clear/多 draw 批处理）**下沉 Swift 侧**，FFM 调用是"动词"而非"对象"。
- 优点：**跨 Java 版本可用**（FFM/JNA/JNI 皆可调 C ABI，Java 17 可走 JNI）；
  回调不经 ObjC block（semaphore→DispatchSemaphore）；iOS/macOS 双平台。
- 缺点：需 swiftc 构建；类型安全退回句柄。

## 2. 1.20.1 现实：没有 SPI，只有 facade

MC 1.20.1（blaze3d 旧世代）不存在 RenderPearl/`GpuBackend`/`PreferredGraphicsApi`。
真实结构（反编译实测）：

```
net.minecraft.** / com.mojang.blaze3d.** 全体调用方（~83 文件）
        │  只调：
        ▼
   RenderSystem  （137 方法：recordRenderCall 线程分派、断言、投影矩阵、初始化）
        │  内部转：
        ▼
   GlStateManager （121 方法、97 GL 调用点；影子状态 + _gl* 包装——裸 GL 文件#1）
   GLX            （glfw 初始化、GL 能力/版本探测、9 处 GLFW 调用）
   GlConst        （GL 常量影子表）
   GlDebug        （KHR_debug 回调——裸 GL 文件#2）
   TimerQuery     （GL32 timer query——裸 GL 文件#3）
                  （口径注：本处按"直调 org.lwjgl.opengl.GL*"计 3 文件；
                   facade-gl-surface.md 按 GL import 含 GLX 变体计 4）
        │
        ▼
   org.lwjgl.opengl.GL* / GLFW → liblwjgl_opengl.dylib → Apple OpenGL.framework (4.1 冻结)
```

被混淆但结构明确的渲染对象（mappings 可查）：
`pipeline/{RenderTarget,MainTarget,TextureTarget,RenderCall}`、
`platform/{Window,Monitor,ScreenManager,NativeImage,Lighting,TextureUtil*}`、
`vertex/{VertexBuffer,Tesselator,BufferUploader,VertexConsumer...}`、
`shaders/{ShaderInstance,Program,ProgramManager,Uniform...}`、
`pipeline`/`platform` 下的 `Gl*` 对象（GlBuffer/GlFramebuffer/GlTexture/GlProgram…）

**结论：vanilla 侧的"接缝"≈ 一个 facade（GlStateManager+RenderSystem+GLX）
+ 一组 pipeline 对象类。全部替换则 vanilla 渲染面 100% 归 Metal。**

## 3. 结构性便利（为什么这事可行）

1. **facade 收敛**：原版 GL 入口集中在 ~5 个类（见 §2），不需要改动 7000 个类。
   `GlStateManager` 的 `_gl*` 语义与 Metal 概念一一可映射（framebuffer→render pass、
   texture/buffer、state→pipeline state）。
2. **执行线程模型已存在**：RenderSystem 的 render-thread + recordRenderCall 队列
   正是 Metal command queue 的对应物；in-flight 帧数已有 `cpu_render_ahead` 概念。
3. **注入工具现成**：Forge 47.4.0 内嵌 Mixin 0.8.5（jar `META-INF/MANIFEST.MF`
   `MixinConfigs` 注册；mods.toml 不支持 `[[mixins]]`）；ASM/coremods 可用；
   `fml.earlyprogresswindow=false` 可关掉早期 GL 窗口。
4. **着色器链完整**：LWJGL 自带 `lwjgl-shaderc`（GLSL→SPIR-V）+ `lwjgl-spvc`
   （SPIR-V→MSL）；上游 `MetalCrossShaderCompiler`/`MetalUniversal` 的 SPIRV-Cross
   参数配置（FLIP_VERTEX_Y/TEXTURE_BUFFER_NATIVE/DECORATION_BINDING/
   资源重映射/point_size builtin；MSL 档按 D25 锁 3.0，INC-42 编码已修）
   为参照；Iris 分支的
   `iris-metal-opengl-semantic-matrix.json` 是 GL→MSL 语义映射的现成参照。
5. **窗口桥有先例**：fork 已演示 `glfwGetCocoaWindow→NSView→CAMetalLayer` 路线
   （`GLFW_NO_API` 创建窗口，Metal 层挂 NSView）；Java 侧只需 AppKit 少量 FFI。
6. **呈现层已验证**：「离屏渲染→全屏三角 blit→`nextDrawable`→present」是三个
   项目共同的呈现模式，兼容任何中间渲染面。
7. **GPU 后端实现可整体借鉴**：上游 ~20 个 Metal* 类的内部逻辑（管线变体缓存、
   transient memory、destruction queue、buffer orphaning、multi-draw 批处理、
   清屏合并）与宿主 MC 版本无关。
8. **Java 侧两条桥可选**：用 Java 22+/25 → metal-jvm/com.prisma.mtl（FFM）；
   留在 Java 17 → Swift C ABI + JNI/JNA。前者复用度高，后者整合包兼容性稳。

## 4. 结构性障碍（真实成本）

1. **Embeddium 0.3.31 是第二渲染器**：Sodium-0.5.8 系，自带 GLRenderDevice +
   直调 LWJGL 的 chunk/multidraw 渲染路径，完全绕过 blaze3d facade。
   选 A 路径必须二选一：移除 Embeddium（损失区块优化+44 处被其 mixin 的点）
   或为 Embeddium 写 Metal 后端（替换其 GLRenderDevice 实现——把第二渲染器也 Metal 化）。
2. **Oculus(mekalus) 是第三渲染器**：Iris 系光影管线，假设 GL 存在；
   移除则光影功能丧失；保留则需逐 pass 对接。
3. **其余直调 GL 的 mod**：JEI/小地图/自定义 shader mod（glodium 用户、
   DarkModeEverywhere 的 core shader、各维度天空 hook）可能绕 facade——
   需逐 jar 扫描 `org.lwjgl.opengl` import 面（可自动化）。
4. **Forge 自有 GL 面**：早期加载窗（ImmediateWindowProvider，可禁用）、
   HUD/模型部件——VulkanMod 作者明示这是 Forge 上整渲染器替换的痛点。
5. **Java/Forge 版本死结**（RESEARCH.md §7）：FFM 路线要 Java≥22 → Forge≥47.4.9；
   Java 17 路线 → FFI 重写为 JNI/JNA + Swift dylib。
6. **GLSL 语义面**：1.20.1 游戏 + mods 的 shader 是 GLSL（含 mod 自定义 core shader），
   需 GLSL→SPIR-V→MSL 全链；mod shader 的兼容性（gl_内建变量、废弃功能）逐案处理。
7. **Apple GL 4.1 天花板是双刃剑**：它解释了为什么上游只支持 26.x——但也是
   ATM9 在 macOS 上性能/兼容问题的根源（无 DSA、无 indirect、无 compute）。

## 5. 建议的目标架构（路径 A 时）

```
mod jar: pixel-on-metal.jar (Forge 47.x, MixinConfigs via MANIFEST.MF)
├─ com.pixelonmetal.backend.*        ← 新版 MetalBackend/Device/Surface
│     （借 upstream Metal* 语义，实现对 1.20.1 的 Gl* 对象替身）
├─ com.pixelonmetal.mixin.*          ← GlStateManager/RenderSystem/GLX/Window/
│     ShaderInstance/Tesselator/LevelRenderer 等的 mixin/重写注入
├─ com.pixelonmetal.bridge.*         ← Java17: JNI/JNA → libpom.dylib
│     或 Java≥22: FFM → libpom.dylib（Swift C ABI，源自 MetalUniversal 形态）
├─ com.pixelonmetal.shaders.*        ← GLSL→SPIR-V(shaderc)→MSL(spvc)+重映射
│     + vanilla core-shader 对应 MSL 库
├─ com.pixelonmetal.compat.embeddium.*  ← （可选）Embeddium Metal 后端
└─ natives/macos-arm64/libpom.dylib, libspvc.dylib, libshaderc.dylib
```

Forge 侧替换面（来自 VulkanMod-Forge 先验）：RenderSystem/Window/Tesselator/
ShaderInstance/VertexBuffer/RenderTarget/TextureUtil/ProgramManager +
LevelRenderer 逐段 + Embeddium/Oculus 决策。

## 6. 推荐推进顺序（与决策无关的公共前缀）

1. 扫描全部 mod jar 的 `org.lwjgl.opengl|glfw` import 面 → 真实兼容范围表
2. GlStateManager/RenderSystem/GLX 方法→Metal 概念映射表（SPI 定义先行）
3. 最小 spike：Forge mod 注入 Window 创建 + 替换 clear/present 路径 →
   CAMetalLayer 上呈现纯色帧（证明桥+生命周期可行）
4. 再决定 A/B 路径与 Embeddium/Oculus 取舍

## 7. As-built 落地架构（P0-P1 实测态，2026-10-27）

§5 的草图与落地后的实际形态对照如下——本节是「现在真的长这样」的图。

### 7.1 Java 侧包结构（`com.pixelonmetal`）

```
PixelOnMetal / PomConfig          ← mod 入口 + -Dpom.* 门控（backend/gl/selftest/
                                     watermark/dumpframes/exitafter/attach.fail/natives）
bridge/    PomBridge              ← JNI 薄层（camelCase 符号；dylib 三级加载：
                                     pom.natives.dir > jar 抽取 > loadLibrary）
           PomHandles/PomNativeException
facade/    PomFacade              ← GL 门面影子状态中枢（纹理/缓冲/FBO 注册表、
                                     clear/viewport/scissor/blend 影子、UPLOADS、
                                     惰性物化 resolveTex/resolveBuf）
           PomDrawEngine          ← draw 下发：懒 cb（一帧一个）/单活 encoder/
                                     pass 决策（LOAD/CLEAR 快照消费）/pipelineKey/
                                     fan→索引展开/drawSkip 分类计数
           PomStats               ← POM_STATE 打点与统计
backend/   PomBuffer/Texture/Framebuffer + Registry   ← GL id→native handle 记录族
           PomVertexArray         ← VAO 影子→vtxDesc（属性槽=数组序，fmt=0 占位）
           PomPipelineCache       ← (vfn,ffn,blendDesc,vtxDesc,colorFmt,depthFmt)→RPS
           PomMtl                 ← GL→MTL 枚举映射 + §E2a 位打包
           PomUploadQueue         ← 上传保序：enqueue 拷出自持 → staging ring(RING=4,
                                     槽按 cb 推进)→pomBlitCopyBufTo{Tex,Buf} 落 cb
shader/    PomShaderChain         ← GLSL→shaderc(SPIR-V)→spvc(MSL) 全链
           PomGlslTransform       ← moj_import 内联（quoted/angle 双轨）+#version
           PomPrograms            ← 程序物化/缓存/释放（shaderDir 参数化）
           PomProgram/PomUboLayout/PomUboShadow ← uniform schema/std140 打包/UBO 影子
mixin/     PomMixinPlugin         ← 条件注入（backend=gl 全拒/noapi 族门控）
           GlStateManagerMixin    ← facade 105/105 拦截壳（含 _upload 复原、
                                     pixelStore 影子、diffuse 放行——纯 Java 不吞）
           RenderSystemMixin      ← flipFrame→Metal present；shader 状态通路
           ShaderInstanceMixin / EffectInstanceMixin ← ctor TAIL 物化程序
                                     （core=shaders/core/，fjn=shaders/program/）
           WindowNoApiMixin       ← GLFW_NO_API 窗口 + CAMetalLayer 挂载点
           GlDebugMixin/TimerQueryMixin ← KHR_debug/timer query stub
surface/   PomPresentLoop         ← RenderSystem.flipFrame 接管：encEnd→pomPresent
                                     →commit→复位；watermark 在 srcTex 角落 pass
           PomSurface             ← CAMetalLayer/device/queue 挂载与查询
diag/      PomSelfTest/PomState   ← 自检（tex→clear→readback 均值断言）+标记发射
```

### 7.2 native 侧（libpom.dylib，Swift 扁平 C ABI）

```
pom.swift      ← 设备/队列/句柄表（pomObj 解析）/错误传播（lastError）
surface.swift  ← CAMetalLayer attach/drawable/present/dump 诊断（alpha=0xFF）
pipeline.swift ← RPS/DSS/sampler/vtxDesc 工厂（位段解码在 Java→packed long）
encoder.swift  ← cmdBegin/rpeBegin/blitBegin/drawIndexed/blitCopy*/encEnd
libpom.swift   ← tex/buf 资源工厂（pomTexCreate/pomBufCreate/pomBufContents）+
                 上传入口（pomTexUploadRegion/pomBufUpload——现为 staging 写入侧）
```

### 7.3 与 §5 草图的差异记录

- `shaders.*` → 实际包名 `shader/*`（无 s）；`compat.embeddium` 已建为
  `mixin/embeddium/`+`compat/PomGl*`（m2a 已落地，p2-integration-plan §m2a）；
- 新增 `facade/`（门面+draw 引擎）与 `surface/`（呈现环）两个包——草图未预测；
- natives 打包：草图写 `natives/macos-arm64/`，实际 `natives/libpom.dylib` +
  `natives/lwjgl/{libshaderc,libspirv-cross}.dylib`（jarJar classifier 不嵌实体，
  改自 jar 携带 + System.load）；
- UBO 走「匿名 uniform block 打包」而非逐 uniform setBytes——shader 链的关键
  设计收敛点（docs/research/uniform-strategies.md）。

### 7.4 帧生命周期时序（as-built）

```
帧开始（首个 draw/upload/attach 需求）
  → PomDrawEngine.ensureCommandBuffer：pomCmdBegin → UPLOADS.flush(cb)
    （staging→blit 编码在 cb 头部，先于一切 pass）
draw：
  → pendingClear 快照消费（per-FBO 表）→ pomPassDescCreate → pomRpeBegin
  → pushTextures（vertex+fragment 双侧 setTexture/setSampler）
  → PomPrograms.flush（UBO→buffer(29) v/f 双侧）
  → pipeline 变体命中（PomPipelineCache）→ pomRpeDrawIndexed
  → drawFbo 切换/新 clear/blit 需求 → endEncoder → 下一 draw 懒开 pass
帧尾：RenderSystem.flipFrame → PomPresentLoop
  → endEncoder → pomPresent（screenTex→drawable，含 watermark pass）→ pomCmdCommit
  → onCommitted 复位（cb/enc/passFbo/dirty 全清）
```

### 7.5 P2 增量（m1 共存底线，2026-10-27）

- `mixin/embeddium/` compat 组：targets=字符串形式（编译期无 embeddium
  依赖），`PomConfig.applyMixin` 按包名前缀 + `pom.compat.embeddium`
  （auto=类路径资源探测）门控。
- `mods.toml [mods."sodium:options"]`：m1 期 `mixin.core=false`
  （Embeddium 渲染接管休眠，chunk 走 vanilla→facade）+
  `context_creation=false` + `modcompat.brandonscore=false`；
  `[[dependencies]]` embeddium `[0.3.31+mc1.20.1]` 单版本 pin
  （MixinTaintDetector 合法化）。
- shader 编译目标 MSL 3.0（D25）；m2-m5 见 `research/p2-integration-plan.md`。
- P2-R1 跨 JNI 范围先验成惯例：新 ABI 入口首行钳/拒（uploadReject/
  uploadStale/irange/scissor0/stencilDropped 计数器已入）。
