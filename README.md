# Pixel on Metal

> **Source-available · [NCRL-1.0](LICENSE)** — Commercial linking is permitted subject to §2.
>
> **AI use:** Check §§3–5 before training, evaluation or runtime integration. Covered parties may have to publish affected model weights and inference code.

> A native Metal 3 renderer for OpenGL-era Minecraft: Java Edition modpacks on Apple Silicon, starting with All the Mods 9.

Pixel on Metal 最初是为 **All the Mods 9（ATM9）** 开发的。我们的目标是让沿用 OpenGL 图形管线的 Minecraft Java 版和模组，在 Apple Silicon Mac 上用原生 Metal 渲染，同时保留玩家熟悉的整合包和已有的渲染优化。

首个目标是 **ATM9 1.1.1（Minecraft 1.20.1 · Forge 47.4.0）**。我们以 **Metal 3** 为开发基准，游戏着色器以 **MSL 3.0** 为编译目标。先让 Embeddium 绘制的区块、游戏手持物和模组界面在同一帧里正确显示，再让其他版本复用这套后端。项目仍在实验开发，尚未发布可安装版本。

**当前分支 `main`：纯色呈现原型。** [切换至 `dev` 查看早期模组实现](https://github.com/ZTJun/pixel-on-metal/tree/dev#readme)。下方截图和计时来自后续的 M1 开发构建，两个分支均未包含该版本的代码。

**NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.**

项目由 ZTJun 独立维护。如有问题，请通过 [GitHub Issues](https://github.com/ZTJun/pixel-on-metal/issues) 联系维护者。

## M1 Prototype：ATM9 实机对比

在项目的第一个里程碑（M1），我们用 macOS 系统 OpenGL 4.1 作为参照，检查 Metal 原型能否正确呈现 ATM9 的地形、水面和模组界面。

![Pixel on Metal 在 ATM9 中呈现的日落、水面和远处山林，右上角可见小地图，底部可见手和快捷栏](docs/images/atm9-metal.webp)

*2026-12-26 · 后续开发构建 · Metal 第 4,800 帧。Apple M5 Max，macOS 26.7.5，2560 × 1440，视距 32 区块，视野 70°，未开启外部光影。*

同一场景下，应用侧平均帧间隔为 **Metal 8.34 ms，OpenGL 8.30 ms**。截至截图这一帧，Metal 最近 512 个帧间隔的 P50 为 **8.3 ms**，P99 为 **8.6 ms**，1% low 为 **113 FPS**。

两条路径各运行了一次，帧间隔都接近 120 Hz 的刷新周期（8.33 ms）。这次没有记录实际上屏时间，显示同步和提交等待的影响仍待确认。仅凭这组数据无法比较渲染性能上限或功耗。

<details>
<summary>查看 OpenGL 与 Metal 的同机位截图、帧时间和测量方法</summary>

![同机位对照：左侧为 macOS 系统 OpenGL 4.1，右侧为 Pixel on Metal](docs/images/atm9-gl-metal.webp)

**左：系统 OpenGL。右：Pixel on Metal。** 两次运行使用同一构建、存档、相机位置、画质设置和 Embeddium 0.3.31。上方单张实机图直接取自 Metal 呈现层，保留原尺寸。这里的并排预览取自两次运行各自入世后的第 1,200 帧，日照和天气一致，游戏时钟相差 47 刻。

将 Metal 源图上下翻转以对齐坐标，再按原始分辨率逐像素比较。**95.25%** 的像素在 R、G、B 各通道的差值都不超过 3（满量程 255）。

| 渲染路径 | 第 2,700 → 3,300 帧 | 第 3,900 → 4,500 帧 | 平均帧间隔 |
| --- | ---: | ---: | ---: |
| macOS OpenGL 4.1 | 4,999 ms | 4,965 ms | 8.30 ms |
| Pixel on Metal | 5,000 ms | 5,008 ms | 8.34 ms |

两次运行的游戏设置均为垂直同步关闭、帧率不限（`maxFps:260`）。帧号从各自启动时算起，每 300 帧记录一次时间戳。双方完成入世后第 1,200 帧的截图后，排除含截图读回的区间（含端点），余下两段各有 600 个帧间隔。平均值为两段总耗时除以 1,200。OpenGL 在渲染事件结束时计数，Metal 在提交后计数。

记录第 4,800 帧时，最近完成的一条 Metal 命令缓冲的 GPU 执行时间为 **8.32 ms**。一帧可能包含多条命令缓冲，无法据此确定截图这一整帧的 GPU 耗时。

这次记录没有 OpenGL 帧时间分位数或同期功耗读数，现有数据也不足以复算任一侧的 P55。截图中的游戏和模组素材权利归各自权利人所有。

</details>

## `main` 分支能运行什么？

This prototype draws a solid purple frame over the Minecraft window. It does not include the ATM9 renderer shown above.

这个原型通过 GLFW 取得 Minecraft 的 macOS 窗口，在窗口上挂载 `CAMetalLayer`，再由 Swift 通过 Metal 提交画面。

**预期画面是一整片深紫色。** 原型在每次渲染结束时提交同一种纯色，可能遮住游戏界面。区块、材质和游戏 UI 的渲染不在这项实验的范围内。

## 从哪读起

1. [PixelOnMetal.java](spike/src/main/java/com/pixelonmetal/PixelOnMetal.java) 在 Forge 渲染事件中获取窗口句柄并指定颜色。
2. [PomBridge.java](spike/src/main/java/com/pixelonmetal/PomBridge.java) 加载原生库，并通过 JNI 调用窗口挂接和呈现函数。
3. [libpom.swift](spike/src/main/swift/libpom.swift) 处理 Cocoa 窗口、Metal 图层和实际呈现。

## 编译原型

目标环境为 Apple Silicon、macOS 14 或更新版本、Minecraft 1.20.1、Forge 47.4.0 和 JDK 17。需安装提供 `swiftc` 和 macOS SDK 的 Xcode 工具链。首次构建需要获取 Gradle 和 Forge 依赖。

从仓库根目录执行：

```sh
./spike/build_native.sh
./spike/gradlew -p spike classes
```

第一步将原生库写到 `spike/src/main/resources/natives/libpom.dylib`。第二步编译 Java 并处理资源，不启动游戏。编译成功后仍需单独验证窗口挂接和画面呈现。

## 设计资料

[架构](docs/ARCHITECTURE.md) · [技术决策](docs/DECISIONS.md) · [设计原则](docs/FIRST_PRINCIPLES.md) · [GL 到 Metal 的映射](docs/SPI_MAP.md)

设计文档也涉及后续的渲染计划。这个分支的原型源码位于 [spike/](spike/)。

## 许可证

本项目有权授权的原创部分采用 [NCRL-1.0](LICENSE)（`LicenseRef-NCRL-1.0`，源码可见），以英文原文为准。适用范围、第三方声明及排除项见 [NOTICE](NOTICE)。截图中的游戏和模组素材不在本许可范围内。既有授权继续有效。

分发时请保留许可全文和署名，标明实质改动及日期，并按第 2 条提供对应的完整可编辑源码和构建、安装材料。组合分发时还需满足替换或重新链接要求。未经相应授权的第三方材料不得纳入新许可。
