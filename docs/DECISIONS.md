# 决策记录 — pixel-on-metal

> 2026-10-26 Session 1。每条含选项、选择与理由。变更须注明日期与新理由。
>
> 编号说明：D4-D7 从未分配（D1-D10 沿用 P0 期编号，SPI_MAP 内的「D1-D9」
> 是其文档内部域编号，与本文件无关）。P1 阶段决策自 D11 起，按发生顺序排布；
> 每条注明 commit 锚点与外部对标审计交叉引用（docs/research/p1-external-audit-*.md）。
>
> **2026-10-27 外部对标复审结论**：三卷审计（metal M-1~M-5 / shader S-1~S-6 /
> java J-1~J-6）对全部高影响决策给出「合规✓」主体结论；捕获并已修真实缺陷
> 7 项（INC-38~44：bigBuf 竞态、noapi swap 噪音、prod natives 布局[Blocker]、
> mixin 签名、MSL_VERSION 编码、blendDescPacked 零值碰撞、import 注释守卫），
> 处置回执见各审计报告末节。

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

## D8 NO_API 接管机制（P0 实测成立）
- `pom.gl=noapi`：Window ctor `GLFW_CLIENT_API→GLFW_NO_API` + `createCapabilities`/`makeContextCurrent` 中和 + GlDebug/TimerQuery stub + GlStateManager 105/105 全封口 → `glfwGetCurrentContext()==0` 断言 = 「屏幕内容必为 Metal 输出」的可编程证明。
- 前提：fmlearlydisplay 必须经 `config/fml.toml` `earlyWindowControl=false` 关闭（直调 GL30C，实测 SIGABRT）。
- 认知修正：mixin 裸名 method 只命中首个重载——多重载方法必须显式签名（FloatBuffer uniforms 实测漏注崩溃）。

## D9 自检/验收通道（spike 失败模式的可编程排除）
- `PomSelfTest`：tex→clear pass→readback→Java 像素均值断言（与游戏内容解耦）。
- 水印画进 present 源纹理（srcTex 右上角 32×32）：屏幕与 dump 同见。
- `POM_STATE:` 结构化标记 + `pom.exitafter` 自动退出 + 端到端验收脚本三段断言。

## D10 bridge 就绪时序——A+B 互防设计（而非二选一）
- **B（提前 init）**：`PomBridge.init()` 前移到 Window ctor 注入点——MTLDevice 创建无窗口依赖，使 selftest/编译链在资源加载期即可用；是「尽量提前」的乐观路径。
- **A（延迟物化）**：facade shader 组永远按「ctor 期缓存 GLSL 源+JSON 元数据 → 首个使用点（program apply）物化」建模——即使 bridge 已 READY 也保留此路径，因为 MTLRenderPipelineState 合成本来就需要 vertexDescriptor+blend 信息（ctor 期不全）。
- 互防语义：**B 提供早可用性，A 提供迟到容忍性**——bridge FAILED 或 init 晚于预期时 A 仍正确；bridge 早 READY 时 A 零成本（首个 apply 即物化）。两者不是替代关系是层次关系。

---

## D11 资源模型：GL id→handle 记录族 + 负 id 内部名空间 + FBO0 替身（P1a，`15fd61f`）

**选择**：所有 GL 对象（texture/buffer/framebuffer/VAO）在 Java 侧建「记录」，
原生句柄惰性物化（`resolveTex/resolveBuf`——记录有 id 无 handle 时现场建）。
内部资源（screenTex、staging ring）用**负 id 名空间**与游戏 id 隔离。
FBO0（GL 默认帧缓冲）物化为持久 `screenTex` 替身纹理。

**理由**：vanilla 大量「先 gen 后用/或不用」的模式使急切物化浪费原生对象；
负 id 使内部资源不污染兼容面；screenTex 替身给「无 FBO 直接画屏」一个真实
渲染目标，present 通道统一从中读取。

**替代与弃因**：急切物化（ctor 即建 MTLTexture）——ctor 期 vertexDescriptor/
blend 不全（D10 已论证）；「FBO0=drawable 直渲」——drawable 生命周期按帧轮转，
无法持有跨帧内容（菜单帧间重绘依赖）。

**外部审计**：见 `p1-external-audit-metal.md` M-2（screenTex 替身读回链）。

## D12 上传保序：staging→blit 编码（往返决策，P1a 设计 → P1c 简化 → P1e 恢复，`2ca1cb0`）

**选择（终态）**：CPU 写入永远落在 staging ring 槽（`pomBufContents` memcpy），
真实 GPU 拷贝由 `pomBlitCopyBufToTex`/`pomBlitCopyBufToBuf` 编码进帧 cb 头部；
RING=4 > 在飞 3 深度；**槽按 cb 推进**（一帧可多 flush，每 flush 推进会削保护）；
retired 槽延迟释放。

**往返史（必须存档）**：
1. P1a 初版即此设计（`0798d74`）。
2. P1c 期间被简化为「shared storage 直写」——当时表象是「staging 不产数据」，
   实为主菜单 dump 黑屏虚警（D19）掩盖下的误判；直写在单元层面「能用」。
3. P1e 世界实测绘旧账：shared `.contents()` CPU 写与在飞 cb 的 GPU 读无保序
   （光照图/动态纹理逐帧 texSubImage 是真实竞态源）→ 恢复 staging+blit。

**理由**：Metal unified memory 的 `.shared` 不等于免同步——CPU 写与 GPU 读之间
没有隐式栅栏；blit 编码在 cb 内获得与 draw 相同的提交序，天然消灭竞态。

**证据**：`uploadFlush=386`（世界 run）、`PomUploadQueue` 实现、D19 结案记录。

**外部审计**：见 `p1-external-audit-metal.md` M-1。

## D13 shader 链：LWJGL 绑定 shaderc/spvc + 匿名 UBO + std140 实证规则（P1b，`eac4e65`/`00e67e8`）

**三个子决策**：
- **绑定选型**：`lwjgl-shaderc`/`lwjgl-spvc` 3.3.1 macos-arm64 natives 在
  Maven Central 实测存在（推翻「需自编译兜底」的旧假设，已更正版本约束记录）
  → 链 = GLSL→shaderc→SPIR-V→spvc→MSL，全程 LWJGL 绑定，零自研编译器。
- **uniform 输送**：vanilla `Uniform` 值容器直读 → 按 std140 打包进**匿名
  uniform block**（成员零改写，GLSL 源不动）→ `setVertex/FragmentBytes`。
  弃逐 uniform `setBytes`：MSL 无独立 uniform 概念，block 化是唯一贴语义路。
- **std140 vec3=12B（审计 B-1 修正）**：glslang `OpMemberDecorate` 实测 vec3
  对齐 16 但**占 12**（挤尾）→ Java 打包 Geom(16,12)；SPIRV-Cross 出
  `packed_float3` 自洽。最初按 16 打包导致 12/61 shader fog 系偏移 +4。

**spvc 选项**：`FLIP_VERTEX_Y` + `FIXUP_DEPTH_CONVENTION` + MSL 4.0（**后被
D25 降为 3.0=30000，INC-42 编码修正**）+
显式 resource binding（UBO→buffer(29) v/f 双侧）。

**外部审计**：见 `p1-external-audit-shader.md` S-1/S-3。

## D14 类加载与 natives 打包三路制（P1b 攻坚，3 轮实测收敛）

**选择**：
- Java 依赖：`minecraftLibrary`（挂 MC classpath，Forge 模块类加载器可见）
  + `jarJar`（prod jar 内嵌 java jar）。
- natives：`lwjgl-shaderc/spvc` 的 classifier dylib **打不进 jarJar**
  （FG6 对 classifier 依赖只写 metadata 不嵌实体）→ 改打进**自己 jar** 的
  `/natives/lwjgl/`，`PomShaderChain` 入口 `System.load` 预载——JVM
  `loadedLibraryNames` 按名命中，衔接 LWJGL 尾段 `loadLibrary` 加载。

**实测教训**：`implementation` 依赖进不了 Forge 模块 CL（NoClassDefFoundError）；
`minecraftLibrary` 是 FG 的版本清单桶，逐行 exclude 防误剥 MC 自带 lwjgl。

**复审勘误（2026-10-27 外部审计 D1）**：jarJar 内嵌路径 `natives/lwjgl/` 不匹配
LWJGL `loadNative` 的探测布局，prod 下 `Shaderc.<clinit>` 必抛——已补
`Configuration.{SHADERC,SPVC}_LIBRARY_NAME` 绝对路径配置（INC-40）。教训：
**dev 通过≠prod 通过**，natives/类加载两链须分别冒烟。

**外部审计**：见 `p1-external-audit-java.md` J-3。

## D15 帧命令模型：一帧一 cb + 单活 encoder + drawSkip 分类不炸（P1c，`130051a`）

**选择**：cb 懒建（首个 draw/upload 需求）一帧一个；render/blit encoder 全局
互斥单活；pass 懒开（openPass 消费 per-FBO clear 快照后 pomRpeBegin）；
不支持的画法（fan→P1e 前、byte-index）走 `drawSkip.<因>` 计数**拒传不炸**。

**理由**：Metal encoder 生命周期强约束（一 cb 内 pass 序列化、同型 encoder
互斥）；drawSkip 把「语义缺口」转成可观测统计而非崩溃——黑帧可定位归因。

**外部审计**：见 `p1-external-audit-metal.md` M-4。

## D16 pending clear：per-FBO 快照 + 失败不消费（P1c 审计/P1d，`ed018c8`）

**选择**：`_clear` 调用点把（mask+色深值）快照进**按目标 FBO 的表**；
openPass 时按当前 passFbo 查表消费；`pomRpeBegin` 失败**不消费**（M-2）。

**理由**：单槽全局掩码在多 FBO 连续 clear 下互相覆盖（Fabulous 实测
clearRebind=608）；快照保留 vanilla「clear 值先于 pass 确定」的时序语义。

**外部审计**：见 `p1-external-audit-metal.md` M-3。

## D17 纹理/采样器双侧下发（P1c 审计 B-1，`f65734f`）

**选择**：`pushTextures` 对 vertex+fragment 两阶段同发
`pomRpeSetVertexTexture/Sampler` + `setFragmentTexture/Sampler`。

**理由**：23 个 core vsh（text/terrain/particle）在顶点阶段 `texelFetch`
光照图/字形表——fragment-only 下发使采样返 0，**主菜单文字全部隐形**且被
nonmono 验收掩盖（背景有内容即过）。教训：像素验收需要语义断言，
「有内容」≠「内容正确」。

**外部审计**：见 `p1-external-audit-shader.md` S-5。

## D18 位序与朝向契约（P1c 两个真实 bug，`130051a`）

- **writeMask**：GL 契约序 RGBA → MTL 是 ABGR 位序——转译放 **native 侧**
  （pipeline.swift），Java 保持 GL 语义。放 Java 侧会污染「记录层=GL 语义」
  的一致性。
- **present UV**：spvc `FLIP_VERTEX_Y` 在 vertex 端统一翻转 → present 采样
  `uv.y=p.y`（弃 P0 的 `1-p.y`）；旧值在 P0 spike 对但 P1 全链下颠倒。

**原则归档**：所有「契约序 vs 实现序」差异的转译一律放边界最近一侧
（native），Java 记录层永远说 GL 话。

## D19 dump 诊断通道：alpha 强制 0xFF + 「实机为证」原则（P1c 调查，`130051a`）

**事实**：`blitToScreen` 沿 vanilla `_colorMask(1,1,1,0)` 禁写 alpha →
screenTex/drawable alpha=0 → dump PNG 按 premultiplied 解码 RGB 乘没 →
「黑屏」虚警（实机 isOpaque 正常）。排查链：帧内 blit 读回（存储有内容）→
fputs 对象身份对照（排除别名）→ `getBytes` CPU 直读（alpha=0 实锤）。

**决定**：`pomDebugDumpTex` 编码前 alpha 强制 0xFF；保留 drawable dump 作
ground truth 通道。**原则：诊断工具输出必须自证可信——验收信号锚定
「用户所见」（实机/drawable），不锚定便利读回路径。**

## D20 mixin 拦截纯度：GL-free Java 状态喂给器不吞（P1d 世界实测，`ed018c8`）

**事实**：`GlStateManagerMixin` 取消 `setup*DiffuseLighting` → 该方法是纯
Java（矩阵变换+喂 `shaderLightDirections` 数组）→ 世界 shader
`LIGHT0_DIRECTION` apply 时 NPE 崩溃。

**规则**：mixin 取消清单按「是否含真实 GL 调用」判定，不按「名字像 GL」；
统计命中保留（inject 计数）但 `ci.cancel()` 只用于真 GL 调用与真拦截语义。

## D21 post 程序缝：EffectInstance ctor TAIL + shaderDir 参数化（P1d，`ed018c8`）

**选择**：`EffectInstanceMixin` 在 `<init>` TAIL 注入 →
`PomPrograms.build(shaderDir="shaders/program/")`；`ShaderInstanceMixin`
用 `"shaders/core/"`。close 释放链同步。

**理由**：core 与 post 程序目录分离是 vanilla 事实；参数化一个方法复用
整条编译链（实测 prog70-77：blur×2/transparency×2/blit×2/entity_outline）。

## D22 世界场景入口：命令行生成 level.dat（P1d 工具链决策）

**选择**：nbtlib 脚本生成最小合法 1.20.1 `level.dat`——DataVersion=3465 +
vanilla WorldGenSettings + **复刻实例 DataPacks 列表**（467 enabled）+
`WasModded`/`ServerBrands`/`confirmedExperimentalSettings` 标记位 →
`-Ppom.world` → `--quickPlaySingleplayer=<世界>`。

**理由**：绕开 Forge 两道确认屏（missing-registry / datapack-mismatch），
世界渲染验证完全脚本化、可 CI。复刻 DataPacks 而非写 `["vanilla"]` 是
第二道屏的关键——datapack 校验按实例清单对齐。

**外部审计**：见 `p1-external-audit-java.md` J-5。

## D23 fan 拓扑：索引三角展开（P1e，`2ca1cb0`）

**选择**：`drawElements mode==6`（TRIANGLE_FAN，Metal 无此拓扑）→ Java 侧读
源索引展开 `(v0,v[k+1],v[k+2])` 为 triangle-list 写 scratch arena（按 cb
轮换），走正常 drawIndexed；支持 u16/u32 任意源索引；byte-index 仍拒传。

**替代与弃因**：geometry shader 模拟（MSL 无 GS）；CPU 顶点重排（源是索引
非顶点，重排顶点浪费带宽）。

**证据**：世界实测 `drawFan=1897`、`drawSkip.fan` 归零、天空穹顶恢复。

**外部审计**：见 `p1-external-audit-shader.md` S-2。

## D24 sampler ABI 三槽 + 纹理单元 16（P1e，`2ca1cb0`）

**选择**：`pomSamplerCreate(sAddr,tAddr,rAddr)` 三独立地址模式（GL WRAP_S≠
WRAP_T 语义不塌缩）；`boundTex[]`/activeTexture 影子 12→16 单元
（`GL_MAX_TEXTURE_IMAGE_UNITS` 报 16）；`glActiveTexture` 影子补同步。

**理由**：单地址模式在 WRAP_S=REPEAT/WRAP_T=CLAMP 混合纹理（部分 GUI/地图
纹理实测存在）上语义错误；12 单元低于 vanilla 实际上限。

---

# P2 决策（preflight 调研 + m1 共存底线）

## D25 Metal 3 / MSL 3.0 目标档（P2 前置）

**选择**：shader 编译目标从 MSL 4.0 降到 **MSL 3.0**（Metal 3 API 域）。
宿主支持 Metal 4/MSL 4.0 是能力上限不是目标档——P2 范围锁定 Metal 3
（MTLCommandBuffer/Event/SharedEvent/Heap/ICB/ArgumentBuffer tier2 等
Metal 3 面世全量；排除 MTL4ArgumentTable/ResourceViewPool/MTL4* 一族）。

**理由**：Metal 3 覆盖全部候选路径（完成追踪/共享事件/堆分配/ICB/
memoryless）；锁定低档扩大可移植面（未来非 apple10 机型/低 macOS 兼容）且
无功能损失——Metal 4 独占特性（参数表/资源视图池）本就在范围外。

**证据**：`PomShaderChain` MSL 版本 40000→30000 后 vanilla core+post
sweep（61+28）全过，无 shader 依赖 MSL4 特性。

## D26 Embeddium 后端路线 = 外科手术式 mixin 替换（方案 C）

**选择**：不动 `RenderDevice.INSTANCE` 字段、不翻译 LWJGL 调用层——
对 Embeddium `gl/*` 包内**每个含 GL 指令的方法**做 `@Inject(HEAD,
cancellable)` 注入-取消，换成 `PomBridge` 语义；保 INSTANCE 壳
（`GLRenderDevice` 对象图即设备）。约 10 个 compat mixin + ~10 个 pom
compat 类。mods.toml 单版本依赖 pin 合法化 taint；`mixin.workarounds.
context_creation=false` 消 WindowMixin 双-redirect 冲突。

**替代与弃因**：
- 方案 A（LWJGL 层全量拦截）：`ngl*` 裸指针签名无法稳定重定向；
  变换 org.lwjgl.opengl.* 未证实可行且破坏 GL 回退。
- 方案 B（INSTANCE 字段交换/GETSTATIC 重定向）：接口 static final
  `@Mutable` 未证实；消费点散布 ~10 处大于 C 的注入面。

**m1 先行态**：`mixin.core=false` 整组关渲染接管——chunk 走 vanilla
路径→已验证 facade；options 页两处 caps 探测由 compat mixin 中和
（`MappedStagingBuffer.isSupported→false` 短路 INSTANCE clinit；
`supportsNoErrorContext→false`）。`mixin.core` 只按包粒度开关，
无法单关 WorldRendererMixin——共存底线即「接管整体休眠」。

**证据**：`docs/research/p2-embeddium-review.md`（31 个 LWJGL 直调
文件清单、调用链图、冲突矩阵、clinit 炸链实证）。

## D27 完成追踪优先于一切资源优化（A1 排序）

**选择**：P2 第一个 native 基建 = **cb 完成追踪**（MTLSharedEvent 单调
帧值，cb 尾 `encodeSignalEvent`；CPU 侧 `signaledValue` 轮询 /
`waitUntilSignaledValue` 阻塞 / `notifyListener` 回调），而非先做
heap/ICB/直写优化。

**理由**：当前 `commit()` 异步但零完成可见性——staging RING=4、
bigArena 轮换、retired 释放全押注「在飞深度≤3」未验证假设。完成信号
是 ring 槽复用许可、Embeddium `GlFence`/`MappedStagingBuffer` 回收语义、
帧围栏 `cpuRenderAheadLimit` 的共同前置。

**落地（A1，2026-10-30）**：`pomEventCreate/Signal/Value/Wait` 四导出；
`ensureCommandBuffer` 节流（signaled &lt; committed-3 → 阻塞等）；
`commitFrame` 封装信号+commit+计数；`pom.sync=1` 金标准慢路径
（`evtSync` 计数，300 帧烟测零超时）。在飞深度假设自此为实测不变量。

**SharedEvent vs DispatchSemaphore**：选 SharedEvent——能表达「等任意
历史帧」（frameIdx 单调值），semaphore 只有固定 N-3 槽语义；上游
MetalUniversal commitWithSignal 是 semaphore 版（更简但表达力低），
GlFence→event 的天然映射使 SharedEvent 一处投资多处复用。

**证据**：`docs/research/p2-metal3-paths.md` §1.1/§1.2；排错参照系
「环槽复用许可=完成信号推导，非 N 帧推算」各家共识（zink timeline /
ANGLE serial / MoltenVK pool / bgfx semaphore / metallum 桶）。

## D28 Embeddium staging：v1 Fallback → m4 起 Mapped+event

**选择**：m1-m3 期间 `MappedStagingBuffer.isSupported` 恒 false（compat
mixin 中和），staging 走 `FallbackStagingBuffer`（uploadData 直写路径）；
m4 完成追踪落地后放行 Mapped（persistent-map 语义对应物 =
`MTLBuffer.contents()` shared 直写 + SharedEvent 槽回收）。

**理由**：Mapped 的 region 回收靠 `glFenceSync`+`glClientWaitSync`——
无 event 基建时放行 = 复用许可无从推导（D27 同源）。Fallback 语义
等价正确（uploadData 走我们已保序的上传通道），代价是额外拷贝。

## D29 multiDraw 第一落点 = 单次 JNI 批（native baseVertex 循环）

**选择**：`ImmediateDrawCommandList.multiDrawElementsBaseVertex` →
一次 `pomRpeMultiDrawIndexedFull` 调用（三数组 JNI 下发），native 侧
逐条 `drawIndexedPrimitives(...baseVertex:)`——ICB/argument buffer
全部缓到测量后（B3/B4 备选档）。

**理由**：Metal `indexBufferOffset` 字节偏移、`baseVertex` 顶点单位
与 Embeddium `pElementPointer`/`pBaseVertex` 语义一一对应无需变通；
ICB 的复杂度（资源 residency 声明+inherit 约束+buffer 生命周期）只有
在 draw-call 计数实测超标时才值得付（MoltenVK arg-buffer CPU 回归
#2146/#2536 证明「用了就快」不成立——先测再采）。

**证据**：`p2-metal3-paths.md` §3.2；`p2-embeddium-review.md` §5。

## D30 健壮性先修批（build 前——审计缺陷即修）

**选择**：源码前预研捕获的可直接修复缺陷当轮修复（不并入后续里程碑）：
zeroReadback OOB（level/format 无视的 memset 越界——唯一确凿内存破坏）、
bufferData alloc 失败直写旧柄（D12 竞态漏网）、负 pixelStore skip OOB、
texSubImage dst 零校验、DEPTH_STENCIL 半接线降级 depth32Float、
scissor 空域 skip、drawIndexed irange 双检查、挂起上传 flush 再对界。

**理由**：Metal 校验失败 = 不可捕获 ObjC 异常 = 进程炸——「跨 JNI 先验
范围」必须在新 ABI 入口扩张**之前**成为惯例（P2-R1），否则 m2/m3 的
大批新入口会把缺陷面放大。

**证据**：`docs/research/p2-robustness-guide.md` 缺口清单；本批提交。

## D31 facade id 命名空间必须与真 GL 隔离（I-5 根因修复，`1902e5d`）

**选择**：全部 facade id 分配器基址抬至 `0x40000000+` 分段——
`bufIds` 0x40000000 / `vaoIds` 0x41000000 / `texIds` 0x42000000 /
`shaderIds` 0x43000000 / `programIds` 0x44000000 / `samplerIds`
0x45000000 / `FBOS.allocate` 0x46000000 / compat `PomGl.nextId`
0x50000000；`uniformIds` 保持 0（无 delete 语义）。

**理由**：facade 激活前的早窗阶段存在真 GL 上下文，第三方 mod
（Flywheel 实证）经真 GL 分配低位 id；其后 `glDelete*` 经 mixin 落到
facade 注册表会把同号 facade 记录误杀（真 GL 语义下进程内 id 唯一、
delete 只杀己物——facade 接管后此不变量被破坏）。高位基址使外来
低位 id 在所有注册表恒 miss——**不依赖「调用方是谁」的不可判定
判定**，结构性免疫，一次覆盖全部 mod 同类误杀路径。

**证据**：事故档案 I-5（POM_DEL 调用者指纹 +
POM_SKIP 失败 id 对账 + allchangedat 自复现验证）。

## D32 Flywheel「不兼容声明」= 元数据关系 + 运行时守卫（Forge 47 无硬机制）

**选择**：mods.toml 声明 flywheel OPTIONAL/ordering=AFTER 依赖（FML 依赖
图可见关系）；运行时 `PomPresentLoop.checkFlywheelBackend()` 首个世界帧
反射 `BackendManagerImpl.getBackendString()`——非 `flywheel:off` 时
`LOGGER.error` 醒目告警（默认 warn；`-Dpom.flwguard=strict` 拒载，
`=off` 关闭守卫）。

**理由**：forgespi 7.0.1 `IModInfo.ModVersion` 接口仅
modId/versionRange/mandatory/ordering/side/referralURL——**无
type/incompatible 字段**（Fabric `breaks`、NeoForge `type="incompatible"`
均不可用于 Forge 47）。硬拒载会把「忘记配置」的默认用户挡在门外，而
`flywheel:off` 语义下 flywheel jar 本身无害（引擎不创建、渲染面休眠），
故守卫粒度对准「backend 是否激活」而非「mod 是否在场」——与 I-9 根因
（原生 GL 直调绕过 facade）精确同构。

**证据**：事故档案 I-9；forgespi-7.0.1-sources IModInfo。

## D33 MultiDraw 批下沉 native 循环（D29 第一落点实施，P2b）

**选择**：`pomRpeDrawIndexedBVN`——三条裸指针列（pElemPtr=i64[]/
pElemCount=pBaseVertex=i32[]）+ iboSize/vboSize/vStride 直传，
native 单次 JNI 循环 baseVertex 索引绘制；对界检查下沉 native
（返=(issued<<32)|skipped 打包，count<=0 不计、-1=参数失败），
替代 Java 侧逐命令 `pomRpeDrawIndexedBV` 的 N 次 round-trip。

**理由**：Embeddium MultiDrawBatch 数百命令×N 次 JNI 是已知的
CPU 编码热点；D29 既定「单次 JNI 批 + native baseVertex 循环」为
第一落点（ICB/arg-buffer 缓档待实测）。Java 保留的只剩语义级防御
——rangeSkip 计数经返回值回填，与旧逐命令版逐条等价。此步亦是
GPU instancing/MDI（Flywheel facade-engine 正路）的编码面地基：
先证「单 cb 批内多 draw」开销模型，再谈 ICB。

**证据**：`PomStats chunk.draw/chunk.rangeSkip` 两键语义守恒；
cert run 下 `chunk.batch` 流量正常即等价性实测。

## D34 RT/图集纹理 private 化（P2b/A3）

**选择**：`pomTexCreate` 加 `storage` 参数（0=shared/1=private/
2=memoryless）；GL 纹理物化（texCreate/materializeTex）与
screenTex → private；clearTex（CPU fill 一次）与泛用路径仍
shared。memoryless 不采纳——FBO 附件跨 pass/帧持存是 GL 语义，
本架构无单 pass 瞬态附件。

**理由**：游戏纹理上传全走 staging→blit GPU 路径（UPLOADS），
`tex.replace` CPU 写唯一调用点是 makeClearTex——private 化无
语义破坏面且免 CPU-coherence 开销。`pomTexUploadRegion` 加
storageMode 守卫（private→error 槽拒传，不炸 ObjC 异常）。

**证据**：调用面审计（pomTexUploadRegion 唯一调用者=clearTex 自填）；
`pomTexReadback`/blit 系对 private 天然兼容（GPU 拷贝，非 CPU map）。

## D35 A2 结案：orphan-time 直写即安全子集，A1 门控同柄重写弃置（P2b）

- **结论**：A2（buffer 上传直写化）在 P2 审计 M 缺口 3 修复期已实质落地——
  `PomFacade.bufferData` 的 fresh-orphan 判据：`pomBufCreate` 本调用新建柄
  （无任何在飞 cb 引用）→ `pomBufUpload` contents() 直写；否则走 staging
  blit 队列。所有 `pomBufCreate` 用 `options=0`=storageModeShared，直写
  语义天然成立（commit 前 CPU 写对同 cb 后编码 draw 有序可见）。
- **A1 门控同柄重写弃置**：利用 MTLSharedEvent 证明「旧柄最后一次被在飞
  cb 引用已退役」从而直写同柄——理论上省一次 orphan 分配，但 orphaning
  本身已实现零竞争，唯一代价是分配扰动（PomBudget 已记账），增量≈0。
- **残留**：staging 队列仍服务纹理路径（private 纹理无 CPU 写面）与
  非-fresh buffer 回退分支——非冗余，保留。

## D36 多批次静态审查制度化为 P2b 认证前置（P2b）

- 认证前 4 批边界审查全过：① JNI ABI 77 导出 ↔ Java 声明零缺口，改动
  签名逐参对齐（`pomTexCreate`+storage / `pomPresent`+minDurSec:Double /
  `pomRpeDrawIndexedBVN` 打包返 Int64）；② BVN 越界判据与旧 Java 路径
  等价，批指针=MultiDrawBatch 持有之 native 内存、同步 JNI 期间存活；
  ③ A3 五处 pomTexCreate 调用点存储模式逐一核对（GL/screenTex→private
  全走 staging-blit；clearTex→shared 唯一 CPU replace；SelfTest→private
  纯 GPU 链路 render-clear+blit readback）；④ A7 限帧映射边界
  （0/260→0）+ 完成回调读写双侧同锁。
- Flywheel 守卫静默 bug 于审查中发现：外层 `Class.forName` 吞掉
  「类名错」情形致零输出——改 `ModList.isLoaded` + API 层
  `BackendManager.isBackendOn()`（比 impl 内部类稳定），实测日志
  `flywheel backend=off` 正确输出。

## D37 GL_COLOR_LOGIC_OP 仿真 = framebuffer fetch，不碰私有 API（I-17，P2c）

- 触发面：vanilla `gui_text_highlight`（EditBox 选区反相）用
  `glLogicOp(GL_OR_REVERSE)`——`dst' = src | ~dst`。Metal 公开 API 无
  逻辑操作码概念；mixin 曾当计数壳吞掉 → 选区渲染为不透明纯蓝。
- **采纳**：fragment 变体 + `[[color(0)]]` framebuffer fetch 入参——
  Apple Silicon TBDR 公开特性，片元内 `src|~dst`（8bit 量化域，与 GL
  定点语义对齐）。`PomLogicOp` 字符串手术生成 MSL 变体，
  `RpsKey` 第 8 元分键；logicOp 生效时 blend enable 位清零
  （GL 语义：逻辑操作码替代 blending）。
- **否决并 flag**：`MTLRenderPipelineDescriptor` 未公开
  `logicOperation` 选择子（ANGLE/Epic 用过）——非公开=审核/稳定性
  风险不可采纳。若 Apple 未来公开该属性，可替换为 pipeline 态直通并
  删除 MSL 变换（flag 位于 `PomLogicOp` 头注）。
- 已知偏差：logicOp 与半透明 blend 并存时实现取逻辑操作码（GL 语义
  相同——blend 被替代）；唯一实际用户 srcAlpha=1 → blended==src，
  无可见偏差。变体物化失败回退基础 ffn 保留半透明近似（`logicOp.noVar`）。

## D38 fb 坐标模型 = GL 底向布局存储，全链恒等直传（I-25，P2d）

- **结论**：游戏 vsh 统一含 `gl_Position.y=-(y)`（SPVC
  `FLIP_VERTEX_Y`），帧缓冲纹理按 **GL 底向上布局存储**；present 采样
  自然翻回（`surface.swift` presentMsl：srcTex 行号=GL 底左 y）。
- **推论**：GL 底向 y **直接等于 Metal 附件行号**——`pomRpeSetViewport`/
  `pomRpeSetScissor`/blit 区域/`readPixels` 一律**恒等直传**；任何形式
  的 `th-y-h`/`1-v` 换算都是 top-down 假设引入的二次翻转。
- **反例教训**：I-25 中 `pushRaster` 曾换算 scissor/viewport → 裁剪窗
  整体平移（列表顶部缺口+底部溢出，用户 128/204px 镜像标尺实锤）。
  viewport 与 blit 的同款换算因全幅/全区域调用面对称而长期隐形——
  **对称调用面不能豁免正确性**。
- **纹理侧同理**：上传字节行 r→MTL 行 r（GL v=0=行 0=上传首行），
  shader uv 直采——与 fb 规则一致，无冲突。
- 已钉为工程不变量；新增 y 转换代码前必读。

## D39 chunk draw 削减 = 合并索引缓冲（baseVertex 烘焙），非 ICB/multi-draw（L2v2，P2d）

- **触发**：I-30 判「CPU 提交路径瓶颈」后寻找 per-draw 编码削减路线；
  L2-ICB spike（4c7a7bd..43d3afe）撞上结构性死锁——
  `supportIndirectCommandBuffers` 管线禁 fragment 直绑
  `[[texture]]/[[sampler]]`（烘入与继承同约束），唯一出路是整套
  纹理绑定迁 argument buffer（wgpu/Dawn 路线），投入产出不抵。
- **API 面普查结论**（三路异步调研，2026-10-30）：Metal 1→4 无
  multi-draw API；`drawIndexedPrimitives(indirectBuffer:)` 仍
  1 call=1 draw；vendor 7 家参考实现零 shipping ICB，三家收敛到
  「一次穿越+native 循环 drawIndexed」= BVN 已是工程最优形态。
- **采纳**：CPU 侧把 `baseVertex` 烘进索引数据——逐命令
  `idx[i]+=baseVertex` 拼进每 (tess,prog) 持久 u32 索引缓冲 →
  每批恒定 1 条普通 drawIndexedPrimitives（26.6k→~410/帧）。
  Metal 1 特性即可、无 flag/跟踪/新 API；triangle-list 纯拼接
  不改图元边界。实装=c989e4e（PomMergeCache+merge.swift，
  `pom.merge` 默认 ON）；BVN 保留为兜底/未落地窗口路径并做
  两段式瘦身。
- **否决**：ICB（fragment 直绑纹理死锁）；每帧 fresh-encode ICB
  （bench §6 已否决）；MTL4（无收益面）；per-command argument
  buffer 迁移（范围过大）。
- **验收**（0.1.0+31246a1-dirty，PomFlat，FABULOUS）：draw/batch
  ≈1.01（~99% 折叠）、cbE=0、FT p50=8.4ms、用户实锤帧尖峰改善
  +32chunks+Fabulous 近 120fps——I-30 主瓶颈正面缓解。
- **正确性命门**（详见事故档案 L2v2 节）：pending src 拷本优先
  /base 须 landSeq≤completedSeq/部分覆盖回退 BVN/同柄写代际
  iboGen 入键/dst 恒换新柄 deferRelease。
