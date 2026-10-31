# 第一性原则 — pixel-on-metal

> 供后续 Agent-Driven 开发复用的不变量与决策基元。每条都附带本次调研中的实证。

## A. 渲染移植的第一性原则

### A1. 接缝决定一切，接缝不存在时一切顺延
任何"替换渲染后端"工程的真实成本 = 接缝的宽度。有 SPI 时成本≈实现一个接口
（metallum ≈ 20 类）；无 SPI 时成本 = 接缝缺失处的全部调用面替换
（VulkanMod 量级）。**先测绘接缝，再谈架构。** 实证：26.x 有
`GpuBackend` 工厂点（一个 mixin 即可）；1.20.1 只有 facade——所以"移植"
实际是"制造接缝"。

### A2. 翻译层 vs 替换层是互斥的战略分叉
- **翻译**（Zink/MoltenVK/ANGLE 式）：保 GL 语义、实现 GL-on-X 驱动——
  兼容面天然完整，但要做两层 API 语义保真，永远慢半拍且有语义死角。
- **替换**（VulkanMod/metallum 式）：在引擎接缝处换掉实现——直通、可控，
  但每一个绕开接缝的调用方都是 bug。
两者不可兼得也不共享代码。**选型必须在开工前定死。**

### A3. mod 生态的 GL 面才是真实工作量
vanilla 渲染面在 1.20.1 收敛到 ~5 个类；但整合包的真实面 =
Σ(每个 mod 的 GL 调用面) + Σ(mod 渲染器)。Embeddium、Oculus 本身就是
**第二、第三渲染器**——替换 vanilla 不等于替换它们。
**"能跑原版"与"能跑整合包"之间差着整个 mod 兼容矩阵。**

### A4. Java↔native 边界是主要摩擦源，应设计成"动词"而非"对象"
FFM/JNI/JNA 每次跨越都有成本；把状态与复合操作下沉 native 侧
（MetalUniversal 把 present/clear/multi-draw 下沉 Swift，`multiDrawIndexedFull`
一次跨越代替 N 次）优于对象包装式调用。回调走 semaphore/句柄而非 ObjC block。

### A5. 版本锁定是级联的，先解最底层的锁
LWJGL 版本 → JVM 版本 → FFM 可用性 → Forge ASM 上限 → mod 兼容——一环套一环。
本项目链：LWJGL 3.3.1（Sodium 系禁止升级）→ Java 17（无 FFM）→ Forge 47.4.0
（ASM ≤ major68）。**先定 Java/Forge 基线，再定桥路线，再谈上层。**

### A6. 可回退性应内建而非外挂
metallum 直接覆盖 `{Metal}`；MetalUniversal 注入 `{Metal,Vulkan,GL}` 回退链——
后者才是生产形态。后端选择必须是**可配置、可回退、可运行时诊断**的
（后端名上报、失败回退、日志可查），否则每次崩溃都要手动拆 mod。

### A7. 着色器是独立的第二战场
渲染 API 之外还有着色器语言面：GLSL→SPIR-V→MSL 的工具链（shaderc/spvc）、
mod 自定义 core shader 的逐案兼容、vanilla 内建 uniform 布局。
它与渲染路径解耦、可并行推进，但工程量与渲染面同量级，不可省略预算。

### A8. 数据先行：先取证，后承诺
所有可行性结论必须落到"我验证过 X 文件/commit/log"级别；
未验证项显式标注。本次实证方法：git merge-base 谱系、ProGuard mappings
零匹配证伪、反编译 grep 测绘 GL 面、hs_err/logs 归因崩溃。

## B. Agent-Driven 开发的可复用原则

### B1. 上下文是 RAM，文件系统是磁盘
重要事实每 2 个操作落盘一次（planning-with-files 2-action rule）；
计划/发现/进度分三个文件——`task_plan.md`（阶段+决策）、
`findings.md`（一切取证）、`progress.md`（操作日志）。
**恢复的 5 问测试**：我在哪/去哪/目标/已知/已做——都能从文件答出。

### B2. 并行子代理要有不重叠的界
可并行任务 = 不同的目录/主题；每个子代理拿全量上下文（无共享记忆）；
read-only 子代理负责取证（grep/glob/read/web），写盘归主代理；
取证结果以"文件路径+类名+行号"粒度回报，非结论性语言。

### B3. 不确定性显式化
`[未确认]` 标记代替沉默；推断与事实分行书写；每个结论附来源。
子代理报告里的推断在并入主文档前要么核实要么保留标记。

### B4. 代码约定遵从宿主，不发明惯例
改 mod 走 Forge 生态（mods.toml/mixin/coremod）；文档遵守仓库工作约定
（中性表述、无人名/版权标识名、游戏文件不入工作区）；构建工具选宿主同款。

### B5. 中性文档即资产
所有工作文档不写机器路径/用户名/人名/密钥——文档被分享/入库时零清理成本；
实例与源码引用用相对/角色名（"整合包实例"、"上游"、"fork-A/B"）。

### B6. spike 是廉价的真相来源
对"能不能"的问题，写最小可运行物（一个 clear-to-drawable 的呈现循环）
胜过读 10 篇文档；spike 产物标记 throwaway，保留与否重新过门。

### B7. 完成要证据，不要断言
"跑通了"= 日志输出 + 截图/退出码；"兼容性"= 逐 jar 扫描的 import 面清单。
verification-before-completion：先跑验证命令，再下完成结论。

## C. 本项目专属不变量

1. **目标钉死**：ATM9-1.1.1 / MC 1.20.1 / Forge 47.4.0 / Java 17（除非另行决策升级）
   / Apple Silicon / Metal（原生全替换——D1 已定，MoltenVK 未采纳）。
2. **资产地图**：上游 Metal* 后端语义（vendor/metallum）+ Swift C-ABI 桥
   （vendor/MetalUniversal）+ shaderpack/RT 编排（vendor/Prisma）+ FFM 绑定
   （vendor/metal-jvm）+ 1.20.1 反编译参照（工作区外，未随仓库发布）+ Forge/LWJGL3
   源码（vendor/）。
3. **不可变约束**：游戏文件不出工作区；LWJGL 版本不升
   （Embeddium 红线）；mixin 走 MANIFEST `MixinConfigs`（Forge 47 规则）。
4. **兼容性铁律**：每次替换一个 GL 面，就给一个回退档（如 `-Dpom.backend=gl`）。
5. **先证接缝再写码**：任何"mod X 直调 GL"断言以 jar 内 import 扫描为准。
