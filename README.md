# pixel-on-metal

> **Source-available · [NCRL-1.0](LICENSE)** — Commercial linking is permitted subject to §2.
>
> **AI use:** Check §§3–5 before training, evaluation or runtime integration. Covered parties may have to publish affected model weights and inference code.

> An experimental Metal rendering backend for Minecraft 1.20.1 (Forge), targeting Apple Silicon macOS — replaces the OpenGL render path via a Swift C-ABI + JNI bridge.
> 实验性项目：在 MC 1.20.1 + Forge 47.4.0 环境下，将渲染路径从 OpenGL 移植到 Metal（Apple Silicon / macOS）。

## 背景

macOS 系统 OpenGL 已冻结在 4.1（无 DSA / indirect draw / compute shader）。本项目按分期路线为游戏接入 Metal 后端：先接管呈现层（present/surface），再以 GL facade 后端语义覆盖 `GlStateManager` 调用面，最终为 Embeddium 提供 Metal 后端实现，并逐期适配 mod 直调 GL 的兼容面。

## 技术要点

- **目标宿主**：Minecraft 1.20.1 / Forge 47.4.0 / LWJGL 3.3.1 / Java 17 / macOS arm64
- **桥接路线**：Java 17 无正式版 `java.lang.foreign`，FFI 走 **Swift 扁平 C ABI + JNI**
- **shader 链**：GLSL → shaderc → SPIR-V → spvc → MSL（全程 LWJGL 绑定，`lwjgl-shaderc`/`lwjgl-spvc`）
- **mixin 注册**：Forge 47 不支持 mods.toml `[[mixins]]`，走 jar `META-INF/MANIFEST.MF` 的 `MixinConfigs` 属性

## 仓库结构

```
mod/        Forge mod 本体（Java mixin/facade + Swift native 桥源码）
spike/      早期可行性验证原型
tools/      辅助脚本（vendor 源码复现、GL 调用面扫描、refmap 生成、性能报告）
docs/       设计文档（架构、决策记录、第一性原理、flag 表、SPI 地图）
```

## 构建前置

- Java 17 工具链（Gradle toolchain 自动解析）
- Xcode / Swift 工具链（native 桥 `mod/build_native.sh`）
- 可选：`tools/fetch_vendor.sh` 按 `tools/vendor.lock` 浅克隆上游参考实现源码到 `vendor/`（不入库）
- 可选：Embeddium compat 编译面需要在工作区外提供 `embeddium-0.3.31+mc1.20.1.jar`（缺失时对应源自动跳过编译）

## 状态

研究/开发中，未发布可用构建。分支说明：`main` 为早期里程碑快照，`dev` 为当前进度快照。

## 许可证

本项目有权授权的原创部分采用 [NCRL-1.0](LICENSE)（`LicenseRef-NCRL-1.0`，源码可见）。适用范围、第三方声明及排除项见 [NOTICE](NOTICE)。既有授权继续有效。

分发时请保留许可全文和署名，标明实质改动及日期，并按第 2 条提供对应的完整可编辑源码和构建、安装材料。组合分发时还需满足替换或重新链接要求。未经相应授权的第三方材料不得纳入新许可。
