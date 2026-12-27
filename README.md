# Pixel on Metal

> **Source-available · [NCRL-1.0](LICENSE)** — Commercial linking is permitted subject to §2.
>
> **AI use:** Check §§3–5 before training, evaluation or runtime integration. Covered parties may have to publish affected model weights and inference code.

> A native Metal 3 renderer for OpenGL-era Minecraft: Java Edition modpacks on Apple Silicon, starting with All the Mods 9.

Pixel on Metal 最初是为 **All the Mods 9（ATM9）** 开发的。我们的目标是让沿用 OpenGL 图形管线的 Minecraft Java 版和模组，在 Apple Silicon Mac 上用原生 Metal 渲染，同时保留玩家熟悉的整合包和已有的渲染优化。

首个目标是 **ATM9 1.1.1（Minecraft 1.20.1 · Forge 47.4.0）**。我们以 **Metal 3** 为开发基准，游戏着色器以 **MSL 3.0** 为编译目标。先让 Embeddium 绘制的区块、游戏手持物和模组界面在同一帧里正确显示，再让其他版本复用这套后端。项目仍在实验开发，尚未发布可安装版本。

**当前分支 `dev`：早期 Forge 模组。** [切换至 `main` 查看纯色呈现原型](https://github.com/ZTJun/pixel-on-metal/tree/main#readme)。下方截图和计时来自后续的 M1 开发构建，两个分支均未包含该版本的代码。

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

## `dev` 分支包含什么？

This branch contains the early Forge mod, Embeddium integration and diagnostic tools. The screenshot shows a later development build.

Java 侧通过 Mixin 接入游戏，记录部分 OpenGL 调用和状态，再通过 JNI 交给 Swift 编码并提交 Metal 命令。着色器经 shaderc 和 SPIRV-Cross 从 GLSL 转为 MSL。

## 编译前准备

- **目标环境**：Apple Silicon、macOS 14 或更新版本、Minecraft 1.20.1、Forge 47.4.0、LWJGL 3.3.1。
- **工具**：JDK 17、Xcode 的 Swift 工具链和 macOS SDK，以及 `uv` 和 Python。设置 `JAVA_HOME` 指向 JDK 17，原生构建脚本会读取其中的 `jni.h`。
- **Git 检出**：请用 Git 检出 `dev` 分支。构建会读取当前提交号和工作树状态，直接下载的源码 ZIP 缺少这些信息。
- **Embeddium 编译依赖**：将 `embeddium-0.3.31+mc1.20.1.jar` 放在仓库同级的 `_external/` 目录。Forge 将它标为运行时可选，但兼容代码在编译时会直接引用其中的类。缺少该文件时 Gradle 会发出警告，继续编译可能因找不到类型而失败。

```text
工作目录/
├── _external/
│   └── embeddium-0.3.31+mc1.20.1.jar
└── pixel-on-metal/
    ├── gradlew
    ├── mod/
    └── tools/
```

## 编译模组

从仓库根目录执行，首次构建需要获取 Gradle、Forge 和其他依赖：

```sh
./mod/build_native.sh
./gradlew :mod:classes
```

第一步将原生库写到 `mod/src/main/resources/natives/libpom.dylib`。第二步编译 Java、生成 Mixin 映射并处理资源，不启动游戏。原生库加载、Mixin 注入和画面呈现需要单独验证。

## 从哪读起

- [模组源码](mod/src/main/java/com/pixelonmetal/) · [Swift 原生实现](mod/src/main/swift/) · [构建脚本](mod/build.gradle)
- [架构](docs/ARCHITECTURE.md) · [GL 到 Metal 的映射](docs/SPI_MAP.md) · [技术决策](docs/DECISIONS.md) · [运行参数](docs/FLAGS.md)
- [spike/](spike/) 保存独立的早期呈现原型，不参与根工程的模组构建。

## 许可证

本项目有权授权的原创部分采用 [NCRL-1.0](LICENSE)（`LicenseRef-NCRL-1.0`，源码可见），以英文原文为准。适用范围、第三方声明及排除项见 [NOTICE](NOTICE)。截图中的游戏和模组素材不在本许可范围内。既有授权继续有效。

分发时请保留许可全文和署名，标明实质改动及日期，并按第 2 条提供对应的完整可编辑源码和构建、安装材料。组合分发时还需满足替换或重新链接要求。未经相应授权的第三方材料不得纳入新许可。
