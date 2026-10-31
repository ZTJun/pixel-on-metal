# GL→Metal SPI 语义映射表 — pixel-on-metal

> 输入：docs/research/{facade-gl-surface,metal-api-surface,embeddium-mekalus-gl-surface}.md。
> 命名约定：Java 侧 `com.pixelonmetal.*`；native 桥 = `PomBridge`（JNI）→ `libpom.dylib`
> （Swift `@_cdecl("Java_com_pixelonmetal_bridge_PomBridge_*")`，形态源自
> vendor/MetalUniversal/src/main/native/MetallumNative.swift 的扁平 C ABI）。
> 「混淆名」列为调研存档中的短名（ehn/egv/…），实现时以实际 SRG/mojmap 名为准。
> 「档位」= 必需 / 可选 / stub（语义见 facade-gl-surface.md §5 三档清单）。

## A. 总览：三层替换面

| 层 | 职责 | Java 实现单元（建议） | Native 实现单元（建议） |
|---|---|---|---|
| **vanilla facade 层** | 把 blaze3d 的 GlStateManager/RenderSystem/GLX 影子状态机与 pipeline 对象（Window/RenderTarget/VertexBuffer/ShaderInstance…）重定向为 Metal 语义；1.20.1 无 SPI，挂点全部自造（mixin redirect/overwrite） | `com.pixelonmetal.facade.*`（**as-built**：PomFacade=门面影子中枢、PomDrawEngine=draw 下发/encoder 生命周期、PomStats）+ `com.pixelonmetal.backend.*`（PomTexture/PomBuffer/PomFramebuffer 记录族+Registry、PomVertexArray、PomPipelineCache、PomMtl、PomUploadQueue）+ `mixin/*`（GlStateManagerMixin/RenderSystemMixin/WindowNoApiMixin/ShaderInstanceMixin/EffectInstanceMixin 等） | `PomBridge` 资源/编码器/pipeline JNI 组（见 §E） |
| **Embeddium 设备层** | 实现 `gl/device/RenderDevice`+`CommandList`+`DrawCommandList` 契约并封堵 9 处旁路泄漏；chunk pipeline 的 mesh 编码/culler/MultiDrawBatch 填充逻辑全复用 | `com.pixelonmetal.compat.embeddium.*`（PomRenderDevice、PomCommandList、PomDrawCommandList、PomTessellation、PomBufferImpl、PomFence） | 复用同一 `PomBridge` ABI；multidraw 走单次跨境批量入口 |
| **呈现层** | GLFW Cocoa 窗口 → CAMetalLayer 生命周期 + 帧末 present | `com.pixelonmetal.surface.*`（PomSurface/PomPresentLoop） | `pomAttachLayer` / `pomConfigureLayer` / `pomPresent`（参考 MetallumNative.swift:1485-1511,1513-1569） |

横切：`com.pixelonmetal.shader.*`（GLSL→SPIR-V→MSL 编译链 + uniform/sampler 重映射），
不归属任何一层但被 facade 层 ShaderInstanceHook 与 compat 层 chunk shader 共同调用。

## B. 逐组映射表

### B1. GlStateManager — 光栅状态组（影子缓存短路语义是契约一部分）

| GL/facade 方法 | 语义 | Metal/JNI 映射 | 档位 | 备注/死角 |
|---|---|---|---|---|
| `_enableScissorTest/_disableScissorTest/_scissorBox` | scissor | `MTLScissorRect`，与 renderArea 求交（上游同法） | 必需 | **D38/I-25 修订：fb=GL 底向存储，GL y=附件行号，恒等直传**——`th-y-h` 换算即双重翻转 bug |
| `_enableDepthTest/_disableDepthTest/_depthFunc/_depthMask` | depth test/write | `MTLDepthStencilDescriptor`→`MTLDepthStencilState`（compare 8 值映射见 metallum MetalConversions.java:143-154） | 必需 | 烘进 depth state 缓存 |
| `_enableBlend/_disableBlend/_blendFunc(Separate)/_blendEquation` +（GL 级补充）`glBlendColor` | blend | `MTLRenderPipelineColorAttachmentDescriptor` blend 字段；factor 15 值（MetalConversions.java:115-129）、op 5 值（:133-141） | 必需 | `_blendColor` 非 vanilla 方法（1.20.1 无）；constant 因子经 encoder `setBlendColor`（上游遗漏，见 §C⑩） |
| `_enableCull/_disableCull` | cull（无 face 参数） | `MTLCullMode.Back` / `.None` | 必需 | vanilla 恒 back，winding 固定 |
| `_polygonMode/_polygonOffset/_enablePolygonOffset/_disablePolygonOffset` | fill mode/depth bias | `MTLTriangleFillMode`；`setDepthBias(constant,slope,0)` | 可选 | vanilla 无 polygonMode 调用；wireframe 顺手可得 |
| `_logicOp/_enableColorLogicOp/_disableColorLogicOp`（ColorLogicState，只用 OR_REVERSE） | 逻辑运算 | **已落地**（I-17/D37）：`PomLogicOp` MSL 变体——fragment 签名插 `[[color(0)]]` fetch 入参 + 16-op 全映射量化运算；`RpsKey` 第 8 元，生效时 blend enable 清零 | 必需（模拟实现） | Apple Silicon TBDR programmable blending；变体失败回退基础 ffn（logicOp.noVar）；私有 `logicOperation` 选择子 flag 不采纳 |
| `_colorMask` | RGBA write mask | `MTLColorWriteMask` 位拼装（MU MTLColorWriteMask.java:22 from()） | 必需 | 烘进 pipeline descriptor |
| `_stencilFunc/_stencilMask/_stencilOp/_enableStencil/_disableStencil`（:625 有 vanilla bug） | stencil | `MTLStencilDescriptor`×2 + `setStencilReferenceValue` | 可选 | 上游不完整（format 有、descriptor 无）→ 需自补；保留 vanilla bug 兼容性待核实 |
| `_clearColor/_clearDepth/_clearStencil/_clear` | 独立 clear | 下一 render pass `loadAction=.clear` 物化；局部 clear 走全屏三角管线（MU Swift:1338-1483） | 必需 | 见 §C「clear 物化」 |
| `_viewport` + Viewport getter | viewport | `MTLViewport`（单视口恒全幅） | 必需 | 多视口不支持（同上游） |

### B2. GlStateManager — 纹理组（14 方法）

| GL/facade 方法 | 语义 | Metal/JNI 映射 | 档位 | 备注/死角 |
|---|---|---|---|---|
| `_activeTexture` | 影子纹理单元（**16 单元** Sampler0-15，P1e/INC-37 扩） | Java 侧影子索引 → `setFragmentTexture(index)` | 必需 | 单元数 16 → MTL texture slot 0-15 |
| `_bindTexture`（固定 TEXTURE_2D） | 绑定到当前单元 | 句柄→MTLTexture 表查询，延迟到 draw 时提交 | 必需 | 与 activeTexture 合成 (unit→texture) 表 |
| `_genTexture/_deleteTexture` | 句柄分配 | `pomTexCreate` 返回 u64 handle / `pomRelease` | 必需 | handle 模型见 §E |
| `_texParameter(i/f)`（4 pname：min/mag/wrap_s/wrap_t） | wrap/filter | `MTLSamplerDescriptor`（MinMag/AddressMode .from() 映射） | 必需 | anisotropy/border 待核实；参数变化→sampler 变体缓存 |
| `_texImage2D` | 纹理创建+上传 | `MTLTextureDescriptor`→`pomTexCreate`+staging `replaceRegion` | 必需 | format：RGBA8/RGB8/RG8/R8/Depth32Float；按 level 建 mip 链；proxy 探测（GL_PROXY_TEXTURE_2D）在 Java 侧拦截返回能力 |
| `_texSubImage2D`（裸地址） | 局部上传 | `pomTexUploadRegion(tex, level, x,y,w,h, ptr, stride)` | 必需 | 裸 long 地址直传 JNI（见 §C⑤） |
| `_getTexImage`（裸地址） | 回读 | blit `copyTextureToBuffer`（带 level）→`pomBufContents` 指针读出 | 必需 | 需 waitUntilCompleted 或共享 event 同步 |
| `_pixelStore`（5 pname） | pack/unpack 对齐 | Java 影子 + Swift 侧按 alignment 排布 staging | 必需 | 仅影响行对齐参数 |
| `_getTexLevelParameter` | mip 尺寸查询 | `MTLTexture.width>>level / height>>level` | 必需 | 按 level 位移 |
| `glCopyTexSubImage2D` | 无 vanilla 调用 | — | stub | 可转发 blit 实现 |
| `glDrawPixels`（legacy） | NativeImage.drawPixels 唯一调用点 | staging buffer→`copyBufferToTexture` blit | 可选 | core 下名义非法，需自兜底 |

### B3. GlStateManager — buffer/VAO 组（10 方法）

| GL/facade 方法 | 语义 | Metal/JNI 映射 | 档位 | 备注/死角 |
|---|---|---|---|---|
| `_glGenBuffers/_glBindBuffer(34962/34963)` | VBO/IBO 句柄 | `pomBufCreate`（MTLResourceOptions=(storage<<4)|(hazard<<8)） | 必需 | target 仅两值 → 角色标记即可 |
| `_glBufferData`（数据+size 两形态） | 上传/分配 | `pomBufUpload(buf, ptr, len)`；dynamic 用 orphanWrite + 尺寸桶池 | 必需 | dynamicBackingPool 参考上游 |
| `_glMapBuffer`(WRITE_ONLY)/`_glUnmapBuffer` | 映射写 | `pomBufContents`（shared storage MTLBuffer.contents()） | 必需 | AutoStorageIndexBuffer 走此路径 |
| `_glDeleteBuffers` | 释放 | `pomRelease`（延迟销毁队列，帧完成后 release） | 必需 | 含 Linux workaround 语义可弃 |
| `_glGenVertexArrays/_glBindVertexArray/_glDeleteVertexArrays` | VAO | **不存在** → Java 侧转成 `MTLVertexDescriptor` 快照 + buffer 绑定表 | 必需 | VAO=编译期顶点布局，进 pipeline 变体 key |

### B4. GlStateManager — FBO 组（12 方法）

| GL/facade 方法 | 语义 | Metal/JNI 映射 | 档位 | 备注/死角 |
|---|---|---|---|---|
| `_glGenFramebuffers/_glDeleteFramebuffers` | FBO 句柄生命周期 | Java 侧 FBO id 分配器 → `PomFramebuffer` 注册/注销（无 native 对象，纯句柄表+附件表） | 必需 | RenderTarget.createBuffers 首行即 gen；destroyBuffers 调 delete |
| `_glBindFramebuffer(36160/36008/36009)` | read/draw 分离绑定 | Java 侧拆 readFbo/drawFbo 两个槽；pass 边界由 drawFbo 切换驱动 | 必需 | 见 §C「FBO read/draw 分离」 |
| `_blitFrameBuffer` | FBO 间拷贝（RenderTarget.copyDepthFrom 唯一调用） | blit encoder `copyFromTexture`（depth 需按格式分派） | 必需 | depth 拷贝用 blit；fabulous 半透明链也依赖 |
| `framebufferTexture2D` | 附件挂接 | Java 侧 FBO 对象记录附件表 → pass descriptor | 必需 | 无运行时对象，纯描述符 |
| `_glCheckFramebufferStatus` | 完整性 | MTL 无等价 → 校验格式组合后恒 COMPLETE | 必需 | 语义降级为「恒真+前置校验」 |
| `getBoundFramebuffer` | 无调用 | — | stub | |
| renderbuffer 五件套 | 无调用 | — | stub | Metal 无 renderbuffer 概念 |

### B5. GlStateManager — shader 组（22 方法）

| GL/facade 方法 | 语义 | Metal/JNI 映射 | 档位 | 备注/死角 |
|---|---|---|---|---|
| `_glCreateShader/glShaderSource/_glCompileShader/_glGetShaderi/_glGetShaderInfoLog/_glDeleteShader` | vs/fs 编译 | 整体改写：GLSL(#version 150)→SPIR-V→MSL，`pomLibCreate(msl)`；log 走编译链错误串 | 必需 | compile/link 两阶段塌缩为「MTLLibrary+MTLFunction」 |
| `_glCreateProgram/_glAttachShader/_glBindAttribLocation/_glLinkProgram/_glGetProgrami/_glGetProgramInfoLog/_glDeleteProgram` | program 链接 | `MTLRenderPipelineDescriptor`（vertex/fragmentFunction）+ `MTLVertexDescriptor`；attrib 绑定→vertex descriptor index | 必需 | bindAttrib 顺序=VertexFormat 顺序（ShaderInstance ctor 语义保留） |
| `_glUseProgram` | 换 program | `setRenderPipelineState`（变体缓存命中） | 必需 | pipeline = program + 光栅状态快照 |
| `_glGetUniformLocation/_glUniform1i/_glUniform{1-4}iv+fv/_glUniformMatrix{2,3,4}fv`（transpose 恒 false） | uniform 上传 | MSL 侧 uniform 打包为 struct → `setVertexBytes/setFragmentBytes` 或 uniform buffer | 必需 | sampler uniform1i → texture slot 绑定；矩阵转置在 GLSL 端已处理 |
| `_glGetAttribLocation` | attrib 查询 | 静态顶点布局表直查 | 必需 | |

### B6. GlStateManager — 顶点/绘制组（5 方法）

| GL/facade 方法 | 语义 | Metal/JNI 映射 | 档位 | 备注/死角 |
|---|---|---|---|---|
| `_vertexAttribPointer/_vertexAttribIPointer`（整型 UV） | attrib 指针 | `MTLVertexDescriptor` attribute(format/offset/bufferIndex)+layout(stride) | 必需 | IPointer→`UShort/UInt/…` 非 normalized MTLVertexFormat（MetalConversions.java:63-111） |
| `_enableVertexAttribArray/_disableVertexAttribArray` | attrib 开关 | vertex descriptor attribute 增删 → pipeline 变体 key | 必需 | |
| `_drawElements(mode,count,type,offset)` | **唯一绘制入口** | `drawIndexedPrimitives`；mode→MTLPrimitiveType（QUADS 已由 sequential 索引展开；FAN 走展开路径）；type SHORT/INT→UInt16/UInt32 | 必需 | 见 §C「triangle fan」 |

### B7. GlStateManager — 查询组

| GL/facade 方法 | 语义 | Metal/JNI 映射 | 档位 | 备注/死角 |
|---|---|---|---|---|
| `_readPixels(B+裸地址)` | 像素回读（截图） | `copyTextureToBuffer`→contents 指针→Java ByteBuffer | 必需 | B 序↔BGRA/RGBA 通道顺序转换 |
| `_getError` | 错误码 | Java 侧影子错误码（吃最近 native 错误后清零） | 必需（影子实现） | 见 §E5 |
| `_getString` | 版本/vendor 串 | 常量表（"Metal"/设备名） | 必需 | getCapsString 硬编码 3.2 的替代源 |
| `_getInteger`（3379 maxTexSize 等） | 能力查询 | MTLDevice 能力表（maxTextureDimension2D 等） | 必需 | proxy 探测由本项+texImage2D 拦截合成 |

### B8. GlStateManager — 纯 CPU 组

| 方法 | 语义 | 映射 | 档位 |
|---|---|---|---|
| `_setupLevelDiffuseLighting`×3 | 固定管线光照（纯 CPU uniform 计算） | 不碰 GPU → 直通保留 | stub |
| `_getActiveTexture`、Viewport getter | 影子查询 | Java 影子直返 | 必需 |

### B9. RenderSystem 分组（137 方法，按组聚合）

| 组 | 方法簇 | 映射 | 档位 | 备注 |
|---|---|---|---|---|
| 分派/断言 | initRenderThread/isOnRenderThread(OrInit)/initGameThread/isOnGameThread/assert*/begin\|finishInitialization | 恒真/直通（线程模型已塌缩） | stub | |
| 帧循环 | recordRenderCall/replayQueue/pollEvents/`flipFrame`/limitDisplayFPS/isFrozenAtPollEvents | replay 队列保留；`flipFrame`→ BufferBuilder.clear → end current pass → `pomPresent` → `commit` → poll（复刻 vanilla clear→swap→poll 顺序） | 必需 | glfwSwapBuffers 整步被 present 替代；FPS 限制走 `pomConfigureLayer` presentMode/displaySyncEnabled |
| 初始化 | initBackendSystem/initRenderer/getCapsString/setupDefaultState/maxSupportedTextureSize/renderCrosshair | `pomCreateDevice`+`pomCreateQueue`；caps 串改 Metal 描述；proxy 探测改能力表 | 必需 | GLX._initGlfw/_init 同组处理 |
| 状态委托 | ~40 个直通 GlStateManager | 随 B1-B8 组同映射 | 必需 | 逐方法不重列 |
| Shader 影子 | fog(start/end/color/shape)/setShaderLights/setShaderColor/setShader(+Instance)/setShaderTexture(16 单元)/setShaderGameTime/lineWidth | uniform 快照 → draw 时打包上传；lineWidth 仅是 uniform | 必需 | setShader=切 pipeline |
| 矩阵 | setProjectionMatrix(+VertexSorting)/setInverseViewRotationMatrix/setTextureMatrix/applyModelViewMatrix/backupProjectionMatrix/getters | 影子矩阵 → uniform 打包；**clip-z 重映射在此或 shader 端实现**（见 §C①） | 必需 | |
| 资源委托 | glBindBuffer/glBindVertexArray/glBufferData/glDelete*/glGen*/glUniform*(Supplier/Consumer 包装) | 同 B3/B5 | 必需 | |
| 杂项 | setupOverlayColor/runAsFancy(Deprecated)/defaultBlendFunc/renderThreadTesselator | 直通/保留 | stub~必需 | defaultBlendFunc→默认 blend descriptor |
| `RenderSystem$a`=AutoStorageIndexBuffer | 共享顺序索引缓冲（quad/lines/通用三实例，map+unmap） | 三个持久 MTLBuffer 预生成顺序索引；QUADS 展开已在其内 | 必需 | QUADS 死角的天然解法位 |

### B10. GLX（11 方法）与 Window(ehn)

| 方法 | 语义 | 映射 | 档位 | 备注 |
|---|---|---|---|---|
| `_initGlfw/_init/_setGlfwErrorCallback/_shouldClose/_renderCrosshair` | GLFW 生命周期 | GLFW 保留（窗口仍在），能力探测改 `pomCreateDevice` | 必需 | `_renderCrosshair`→保留 CPU 实现 |
| `getOpenGLVersionString/_getCpuInfo/_getRefreshRate/_getLWJGLVersion` | 信息串 | 常量/Metal 设备名 | 必需 | F3 显示用 |
| `make×2` | 上下文制造 | 无 GL 上下文概念 → no-op 返回 | stub | |
| `ehn` Window ctor（3.2core hints→glfwCreateWindow→makeContextCurrent→GL.createCapabilities） | 上下文创建 | hints 段改写：`GLFW_CLIENT_API=GLFW_NO_API`（免白建 NSOpenGLContext）+ 去 GL 版本/profile hints；`makeContextCurrent/GL.createCapabilities` 整段 mixin 移除 → `PomBridge.attachToWindow(glfwWindow)`（主线程） | 必需 | Embeddium WindowMixin 同点改写（§D 泄漏 8） |
| `updateDisplay` | =flipFrame | 同 B9 帧循环 | 必需 | |
| setErrorSection/setMode/toggleFullscreen/setGuiScale/setFramerateLimit/close/回调×5 | 窗口管理 | GLFW/纯字段直通保留 | 必需 | setErrorSection=纯字符串字段直通；MacosUtil 全屏分支保留待核实 |

### B11. 对象级映射（egv/eim/eio/fki/eia/ehk/RenderSystem$a）

| 混淆对象 | 语义 | Metal/JNI 映射 | 档位 | 备注/死角 |
|---|---|---|---|---|
| `egv` RenderTarget | FBO 对象（frameBufferId/colorTextureId/depthBufferId） | `PomFramebuffer`：{color MTLTexture, depth MTLTexture(Depth32Float), stencil?} + pass descriptor 模板 | 必需 | `copyDepthFrom`=唯一 blit；`blitToScreen`=blit_screen shader 画 quad（走正常 draw 路径非 blit） |
| `egs` MainTarget | 主缓冲（AttachmentState 位或+尺寸回落） | 同 RenderTarget，color=呈现源纹理 | 必需 | 呈现源=离屏纹理→present pass |
| `eim` VertexBuffer | gen×2+VAO+upload+drawWithShader（每帧 uniform 注入：Sampler0-11+MV/Proj/IViewRot/ColorModulator/Glint/Fog×4/TextureMat/GameTime/ScreenSize/LineWidth+setupShaderLights→shader.apply→draw→clear） | `PomVertexArray`=顶点描述符快照+双 MTLBuffer；drawWithShader=绑定全部 uniform/textures→pipeline 变体→drawIndexed | 必需 | uniform 注入点=每次 draw 的 byte push |
| `eio` VertexFormat + `eip` VertexFormatElement + `eih` DefaultVertexFormat(13 种) | 顶点布局（Usage POSITION/NORMAL/COLOR/UV/PADDING/GENERIC；FLOAT→Pointer 非 FLOAT→IPointer） | `MTLVertexDescriptor`；IndexType SHORT/INT→UInt16/32；Mode 8 值映射（QUADS→sequential 索引展开；FAN→展开；TRIANGLE_STRIP→MTL TriangleStrip；LINES/LINE_STRIP→Line/LineStrip；DEBUG_*同 LINES） | 必需 | PADDING/GENERIC 元素跳过或按 dummy |
| `fki` ShaderInstance（ctor 读 core/*.json；apply()=BlendMode.apply→useProgram→sampler uniform1i+activeTexture+bindTexture→uniform.upload()；16 公开 uniform） | shader program+uniform 容器 | `PomProgram`={MTLLibrary, vertexFn, fragmentFn, blendDesc, vertexLayout, uniformSchema}；apply=pipeline 变体解析+texture slot 绑定+bytes push | 必需 | GlslPreprocessor(#moj_import+#version 150) 保留在编译链前端 |
| `ehz` Shader/`ehx` Program/`ehy` ProgramManager | 编译单元 | 编译链内部对象，不出 ABI | 必需 | |
| `eia` Uniform/`ehs` AbstractUniform（UT_INT1..MAT4，dirty 恒上传） | uniform 值容器 | Java 侧保留值；flush 时 `setVertexBytes/setFragmentBytes` | 必需 | dirty 失效恒上传语义直接接受 |
| `eht` BlendMode/`ehw` FogShape | JSON blend 解析/fog 形状 | BlendMode→pipeline blend 字段缓存；FogShape→uniform | 必需 | |
| `ehk` NativeImage（RGBA/RGB/LUMINANCE_ALPHA=RG/LUMINANCE=R；upload/download/downloadDepthBuffer/drawPixels） | CPU 图像↔纹理 | format→MTLPixelFormat 表 + swizzle；upload=replaceRegion；download=blit 回读 | 必需 | luminance 语义见 §C⑥ |
| `eil` Tesselator/`eie` BufferBuilder/`eif` BufferUploader | 纯 CPU 顶点拼接 | 不替换（纯 CPU），BufferUploader.drawWithShader→VertexBuffer 路径即可 | stub | |
| `eic` TimerQuery/`ehb` GlDebug | gpuUtilization/KHR_debug | §C⑪ stub；GlDebug→Metal validation layer 开关 | 可选 | |
| `egu` RenderPipeline/`ehf` Lighting | 死代码/纯 CPU | — | stub | |
| `ehu`/`ehv`/`fjn` Effect 族（Effect/EffectProgram/EffectInstance + PostChain/PostPass） | post 链 program + aux FBO 编排（fabulous 半透明、outline 发光描边、effectChain 视角效果必经） | 同 `fki` 映射：`PomProgram` 复用 + `PomFramebuffer` 附件表（含 auxtargets 与主 RenderTarget 引用）；pass 调度由 drawFbo 切换驱动 | 必需 | 不做则 G5「完整可玩」在 EffectInstance ctor 炸；pass 链=多 PomFramebuffer + 全屏 quad draw |
| `egw` TextureTarget/`egt` RenderCall/`ehc` GlUtil | 平凡子类/函数接口/GLX 委托 | 直通/继承父映射 | stub | |
| `RenderSystem$a` AutoStorageIndexBuffer | 顺序索引三实例 | 预生成 MTLBuffer | 必需 | 见 B9 |

## C. 语义缺口处置决策表

| # | 死角 | 上游处置参考 | 本项目选择 | 理由 |
|---|---|---|---|---|
| 1 | clip-z（GL[-1,1] vs Metal[0,1]） | 上游仅 SPVC FLIP_VERTEX_Y 解决 V 翻转，z 未处理（metal-api-surface.md §4、facade §6①） | **实现**：MSL 端 vertex epilogue 注入 `z=w*0.5+z*0.5`（或投影矩阵预乘），与 Y 翻转同点处理 | vanilla 投影矩阵按 GL 构造，z 不 remap 深度全错 |
| 2 | triangle fan | MU Swift 重索引展开（MetallumNative.swift:334-378 `writeIndexedTriangleFanIndices`、:1303-1336 `drawIndexedPrimitivesTriangleFan`）；Java 哨兵 TriangleFan(5L)（MTLPrimitiveType.java:13,28）；metallum 直接重索引（MetalConversions.java:163-165）；fan×multiDraw/indirect 抛异常（MetalRenderPass.java:237-239,265-267） | **实现**：非索引 draw 瞬时生成 (0,i+1,i+2) 索引；索引 draw 借 Swift 展开函数；chunk multidraw 路径不接收 fan（上层无此组合） | vertex 用量少（clouds/debug），CPU/GPU 展开皆可 |
| 3 | logicOp（16 值，实际只用 OR_REVERSE） | 上游无痕迹 | **已落地**（D37/I-17）：`PomLogicOp` fb-fetch——`[[color(0)]]` 入参 + 16-op 全映射 `uint4` 量化表达式；私有 `logicOperation` flag 否决 | Metal 无公开逻辑 op；使用面窄（选择框类高亮） |
| 4 | glDrawPixels | 上游无痕迹（core 名义非法） | **实现**：staging buffer→`copyBufferToTexture` | NativeImage.drawPixels 唯一调用，路径短 |
| 5 | 裸 long 地址传输（texSubImage/readPixels/getTexImage） | 上游 FFM MemorySegment；本项目 JNI 直接传 `jlong` 地址→`UnsafeRawPointer` | **实现**：`pom*FromPtr`/`pom*ToPtr` 形态 ABI；LWJGL 侧地址经 `MemoryUtil.memAddress` | Java 17 无 FFM，裸地址是唯一零拷贝通路 |
| 6 | luminance 格式（LUMINANCE=R8、LUMINANCE_ALPHA=RG8） | MTLTextureView swizzle 能力存在（metal-jvm MTLTextureSwizzle） | **实现**：R8→swizzle(r,r,r,1) texture view；RG8→(r,r,r,g)；或 shader 采样重排 | shader 采样语义 L=(l,l,l,1)，单靠格式映射不够 |
| 7 | FBO read/draw 分离（36160/36008/36009） | RenderTarget.bindRead/bindWrite 分离槽 | **实现**：Java 侧双槽影子；blit 时 read 槽作 src、draw 槽作 dst | copyDepthFrom/截图依赖正确分流 |
| 8 | 纹理单元绑定（12 单元影子） | Sampler0-11→MTL texture slot 0-11 | **实现**：unit→(texture,sampler) 影子表，draw 时一次性 setFragmentTexture×n（**P1e 修订：影子扩至 16 单元**，GL_MAX_TEXTURE_IMAGE_UNITS/Sampler0-15） | 与 GL 语义 1:1 |
| 9 | stencil | 上游 format 支持但无 MTLStencilDescriptor（不完整，metal-api-surface.md §4） | **实现（自补）**：MTLDepthStencilDescriptor.front/backStencil + setStencilReferenceValue；格式升 Depth32Float_Stencil8 | vanilla stencil 三件套在用（:625 bug 语义保留待核实）；**P2 修订（D30）**：当前 DS 格式作 depth 附件会触发 Metal「DS 格式须同纹理 stencil 附件」校验——`glToMtlFormat` 降级 DEPTH_STENCIL→depth32Float + `stencilDropped` 计数；真 stencil 物化（pomPassSetStencil ABI + RpsKey.stencilFmt）留 P2-C1 |
| 10 | constant blend color | 映射存在但缺 `setBlendColor`（疑上游 bug，metal-api-surface.md §4） | **实现**：`pomRpeSetBlendColor(enc,r,g,b,a)` 直调 `setBlendColorRed:green:blue:alpha:` | 补上游遗漏，成本一行 |
| 11 | occlusion/timer query | CPU 假实现 nanoTime（MetalGpuQueryPool.java:11-49 OptionalLong 池）；MTLCounter/VisibilityResult 可做真 | **stub**（CPU 假实现），后期用 MTLCounter 补真 | 仅喂 gpuUtilization 遥测，无正确性依赖 |
| 12 | 独立 glClear 物化 | 延迟为下一 pass loadAction=.clear；局部 clear 走全屏三角管线（metallum MetalCommandEncoder.java:350-399,697-722；MU Swift:1338-1483 已核验 clearColorDepthTexturesRegion+clearDraw） | **实现**：同双路径——pass 边界 clear 物化 + 中途 clear 用预编译 clear pipeline | Metal 无独立 clear 命令 |
| 13 | polygon offset | `setDepthBias(constant,slope,0)` | **实现** | 1:1 |
| 14 | 多视口 | 单视口恒 (0,0,w,h,0,1) | **实现**：恒全幅 viewport | vanilla 只用单视口 |
| 15 | scissor | MTLScissorRect 与 renderArea 求交 | **实现**：同上，**D38/I-25 修订为恒等直传**（GL 底向 y=附件行号，无翻转） | encoder 级设置 |
| 附 | polygonMode(GL_LINE 填充) | PolygonMode.WIREFRAME→MTLTriangleFillMode.Lines | **可选**（顺手可开 wireframe） | vanilla 无调用 |
| 附 | lineWidth>1/GS/transform feedback/primitive restart | 上游不支持无仿真 | **stub**：lineWidth 仅 uniform；其余报错 | 无调用面 |

## D. Embeddium 设备层契约映射

### D1. RenderDevice（vendor/embeddium …/gl/device/RenderDevice.java:6-25）

| 契约方法 | GLRenderDevice 原语义 | PomRenderDevice（Metal）映射 |
|---|---|---|
| `INSTANCE = new GLRenderDevice()`（:7 硬编码单例） | 全局设备 | mixin/compat 替换为 `PomRenderDevice` 单例（或 fork 字段） |
| `createCommandList()`（:9） | 返回 ImmediateCommandList（checkDeviceActive 门禁） | `PomCommandList`（同门禁语义；内部持帧内 encoder） |
| `makeActive()/makeInactive()`（:19-20；GL 实现 :32-51） | stateTracker 复位 + BufferUploader.reset | 影子状态复位 + encoder 生命周期对齐 |
| `getCapabilities()`（:22） | **泄漏 GLCapabilities** | 改造：返回自定义 `PomCapabilities`（接口签名需 patch）或返回 null+消费端全替换（BufferStorageFunctions:21-41 一并改） |
| `getDeviceFunctions()`（:24） | bufferStorageFunctions 表（本版仅此项，DeviceFunctions.java:5-15） | `PomDeviceFunctions`：bufferStorage→MTLBuffer 创建路径（multidraw 映射见 D3，非经此表） |

### D2. CommandList（…/gl/device/CommandList.java:13-54，全 18 抽象方法+close default）

| 方法 | GL 语义 | Metal 映射 |
|---|---|---|
| `createMutableBuffer()` | glGenBuffers 句柄 | `pomBufCreate(shared)`→PomMutableBuffer |
| `createImmutableBuffer(size,flags)` | glBufferStorage | `pomBufCreate` 带 MTLResourceOptions；PERSISTENT→shared storage mode |
| `createTessellation(GlPrimitiveType,TessellationBinding[])` | VAO+attrib 绑定（GlVertexArrayTessellation:15-34） | `PomTessellation`={MTLPrimitiveType, vertexDescriptor, buffer 绑定表}——**VAO 概念消除** |
| `bindVertexArray/unbindVertexArray` | glBindVertexArray | Java 侧 current-tessellation 引用赋值（无 native 调用） |
| `uploadData(buf,ByteBuffer,usage)` | glBufferData | `pomBufUpload`（dynamic→orphan 轮换） |
| `copyBufferSubData` | glCopyBufferSubData | blit encoder `copyFromBuffer:toBuffer:` |
| `bindBuffer(target,buffer)` | 状态 tracker | Java 影子（draw 时按 slot setVertexBuffer/setIndexBuffer） |
| `allocateStorage` | 空 glBufferData（对已有 GlMutableBuffer 重分配，SharedQuadIndexBuffer.grow 反复调用） | `pomBufCreate` 定长新 handle → 释放旧 handle、新 handle 回写 buffer 对象 |
| `deleteBuffer/deleteVertexArray/deleteTessellation` | glDelete | `pomRelease`（延迟销毁队列） |
| `flush()` | NO-OP | NO-OP（或提交 pending blit） |
| `beginTessellating(tess)` | 绑 VAO→返回 drawList | 记录当前 PomTessellation→返回 PomDrawCommandList |
| `mapBuffer(offset,length,flags)/unmap/flushMappedRange` | glMapBufferRange（PERSISTENT/COHERENT/WRITE 校验矩阵 :164-188） | shared MTLBuffer `.contents()+offset` 直返 ByteBuffer；flags 校验矩阵保留；flushMappedRange→shared 无需 flush |
| `createFence()` | glFenceSync（:229-231） | `pomSharedEventCreate`→MTLSharedEvent 句柄 + 空 cb signal 提交（见 D4#7） |

### D3. DrawCommandList（…/gl/device/DrawCommandList.java:5-16）

| 方法 | GL 语义 | Metal 映射 |
|---|---|---|
| `multiDrawElementsBaseVertex(batch,indexType)` | nglMultiDrawElementsBaseVertex（GLRenderDevice.java:273-278），batch=裸指针三元组（MultiDrawBatch.java:13-15 pElementPointer/pElementCount/pBaseVertex） | `pomRpeMultiDrawIndexedFull(enc, prim, indexType, indexBuf, int[] params, int count)`——**单次 JNI 跨境**，Swift 侧循环 drawIndexedPrimitives（Swift :1219-1248 形态直借）；**pElementPointer 元素=index buffer 内字节偏移**（u64 指针语义，SectionRenderDataStorage.java:94,99 按 `*4` 写入）——喂 Swift 三元组前 `>>log2(indexSize)` 转 index 单位，或 Swift 侧改签名直接收字节偏移跳过内部乘法；Java 侧把三个分离数组（long*+int*+int*）物化为 int32 三元组 |
| `endTessellating()` | unbind VAO | 清 current-tessellation 引用 |
| `flush()/close()` | endTessellating if active | 同左 |

### D4. 九处泄漏点处置

| # | 泄漏点（位置） | 处置 | 方式 |
|---|---|---|---|
| 1 | `GLCapabilities` 返回类型（RenderDevice.java:4,22；BufferStorageFunctions:21-41 消费） | **替换**：`getCapabilities()` 签名改 PomCapabilities；BufferStorageFunctions 改读 device 能力枚举 | 源码 patch（compat 层整体替换 gl/device 包） |
| 2 | `GlBuffer`/`GlVertexArray` 构造内 glGen*（GlBuffer.java:10；GlVertexArray.java:13） | **替换**：GlObject.handle 语义改 u64 native handle；构造改 `pomBufCreate`；GlVertexArray 整类退化为 descriptor 持有者 | 替换 |
| 3 | `GlAbstractTessellation.bindAttributes` 直调 glVertexAttrib(IPointer)（GlAbstractTessellation.java:28-34） | **替换**：attrib 定义收集到 PomTessellation vertexDescriptor，不逐次下发 | 替换（VAO 模型→descriptor 模型） |
| 4 | `gl/shader/*` 全家（GlShader/GlProgram/GlUniform*/GlUniformBlock，与 CommandList 平行） | **替换**：chunk shader GLSL→MSL 编译链；uniform 散设→bytes push 或 uniform buffer | 替换（复用 facade shader 链） |
| 5 | `ChunkShaderInterface.bindTexture` 用 GlStateManager._activeTexture/_bindTexture（ChunkShaderInterface.java:48-53） | **旁路可用**：facade 层已接管这两个方法 → 自动落到 Metal 路径；仅需保证 slot 映射一致 | 免改（借 facade 接管红利） |
| 6 | `TerrainRenderPass.startDrawing/endDrawing` 委托 vanilla RenderType state（TerrainRenderPass.java:61-68） | **旁路可用**：RenderType.setupRenderState→GlStateManager→facade 接管 | 免改 |
| 7 | `MinecraftClientMixin` glFenceSync/glClientWaitSync/glDeleteSync 帧前围栏（MinecraftClientMixin.java:69-70,78-84，注入于 runTick RETURN = flipFrame commit 之后） | **替换**：glFenceSync→新建空 command buffer 仅 `pomEventSignal` 后立即 commit（串行 queue 完成顺序性保证等价 glFenceSync 语义，且避免「signal 编码进未 commit cb→wait 死锁」）；ClientWaitSync→`pomEventWait(ev,value)` 阻塞；DeleteSync→`pomRelease` | 替换（MTLSharedEvent 承载；时序方案=review I-1 选项 a） |
| 10 | `GlFence` 三方法直调（glGetSynci:23/glWaitSync:40/glDeleteSync:44，经 createFence 间接可达，StagingBuffer persistent-map 路径调 `sync()` 阻塞） | **替换**：isCompleted→`pomEventValue≥v`；sync→`pomEventWait`；delete→`pomRelease` | 替换（同 #7 承载） |
| 8 | `WindowMixin` 的 GL.createCapabilities/WGL（WindowMixin.java:61,79-91；early window :66-68） | **整段作废**：GL.createCapabilities redirect 删除；WGL 分支 Windows-only 本已死代码；early window provider=embeddium 需显式禁用 | 替换（随同 facade 的 Window ctor 改写一并处理） |
| 9 | 枚举携 GL 常量：GlPrimitiveType/GlIndexType/GlBufferUsage/GlBufferTarget/GlVertexAttributeFormat/GlBufferStorage|MapFlags | **枚举重映射**：getId() 返回值改 Metal 枚举值（MTLPrimitiveType/MTLIndexType/MTLResourceOptions/MTLVertexFormat）；QUADS→sequential 索引；fan 不存在于 chunk 路径 | 枚举重映射 |

补充：`SharedQuadIndexBuffer`（IndexType enum :75-113 顺序索引生成、:45-56 grow；非排序 pass 共享索引）→ 直接生成 MTLBuffer 顺序索引；排序 pass per-region index arena+copyBufferSubData → blit copy 即可。VANILLA_LIKE stride28 / COMPACT stride20 顶点 → 两张固定 MTLVertexDescriptor。

## E. JNI ABI 骨架定义（libpom.dylib ↔ PomBridge）

### E1. 句柄模型

- `jlong` = 被 retain 的 ObjC 对象指针位（同 MU `retainedPointer`/`metallum_release_object` 形态）；`0` = null/失败。
- 规则：**Java 持有、Java 释放**。每个 create 函数配 `pomRelease(long h)`；GC 侧用 Cleaner + 帧末 destruction queue 兜底（GPU 在用资源延迟 3 帧 release）。
- Swift 入口全部 `autoreleasepool` 包裹（MU 通篇惯例）。

### E2. 函数分组（JNI 名 = `Java_com_pixelonmetal_bridge_PomBridge_<name>`，Swift 内部 helper 前缀 `pom_`）

| 组 | 代表函数（伪签名） | 对应 Metal |
|---|---|---|
| device/queue | `long pomCreateDevice()` `long pomCreateQueue(long dev)` | MTLCreateSystemDefaultDevice / makeCommandQueue |
| cmd buffer | `long pomCmdBegin(long queue)` `void pomCmdCommit(long cb)` `int pomCmdStatus(long cb)` | MTLCommandBuffer 生命周期 |
| render pass | `long pomPassDescCreate()` `void pomPassSetColor(long pd,int i,long tex,int load,int store,double r,g,b,a)` `void pomPassSetDepth(...)` `long pomRpeBegin(long cb,long pd)` `void pomEncEnd(long enc)` | MTLRenderPassDescriptor + encoder |
| blit | `long pomBlitBegin(long cb)` `void pomBlitCopyTexToBuf(long srcTex,int level,...)/BufToTex(long dstTex,int level,int dstX,int dstY,...)/TexToTex(...)` `void pomBlitCopyBufToBuf(long src,long dst,long srcOff,long dstOff,long size)` `void pomBufUpload(long buf,long ptr,long size,long offset)` | MTLBlitCommandEncoder（tex 端均带 level）；**dst origin 必带**（texSubImage2D offset，R2 修正） |
| resource | `long pomTexCreate(long dev,int fmt,int w,int h,int mipLevels,int samples,int usage)` `void pomTexUploadRegion(long tex,int level,int x,y,w,h,long ptr,int stride)`（**B4 修订：改 staging-blit 入队**，当帧 cb 内 flush 保序） `long pomTexCreateView(long tex,int newFmt,int swR,int swG,int swB,int swA)`（swizzle=MTLTextureSwizzle raw，-1=保原通道；luminance→rgba swizzle view） `long pomTexReadback(long queue,long tex,int level)`（返 staging buf 句柄；queue 必传调用方队列——同队列提交保证在先 cb 有序，跨队列无序竞态） `int pomDebugDumpTex(long queue,long tex,String path)`（getBytes→PNG，同 queue 约束） `long pomBufCreate(long dev,long size,int options)` `long pomBufContents(long buf)` `void pomRelease(long h)` | MTLTexture（mip 链按 mipLevels 建）/MTLBuffer；readback/dump 为自检通道 |
| pipeline | `long pomLibCreate(long dev,String msl)` `long pomFnCreate(long lib,String name)` `long pomRpsCreate(long dev,long vfn,long ffn,long blendDescPacked,long vtxDescPacked,int colorFmt,int depthFmt,int stencilFmt)` `long pomDssCreate(long dev,int cmp,int wr,long stencilPacked)`（wr 用 int 不用 boolean——jboolean ABI 瑕疵） `long pomSamplerCreate(long dev,int min,int mag,int mip,int sAddr,int tAddr,int rAddr,float lodMin,float lodMax)`（**P1e 修订：单 addr→S/T/R 三独立槽**，GL WRAP_S≠WRAP_T 不塌缩）；`long pomVtxDescCreate(int attribCount,long attribsPtr,int layoutCount,long layoutsPtr)`（**P1c 定稿**，编码见 §E2a；返回 retained MTLVertexDescriptor 句柄，pomRelease 释放。vtxDescPacked 禁传小整数） | MTLLibrary/Function/RenderPipelineState（**B2 修订：附件格式进 key**）/DepthStencilState/Sampler（mipFilter+LOD clamp） |
| encoder ops | `pomRpeSetPipeline/SetDss/SetVertexBuffer/SetFragmentBuffer/SetVertexTexture/SetVertexSampler/SetFragmentTexture/SetFragmentSampler/SetVertexBytes/SetFragmentBytes/SetViewport/SetScissor/SetBlendColor/SetDepthBias/SetFillMode/SetCullMode/SetFrontFacing` | encoder setters；**B1 补 vertex 纹理组、B3 slot 约定**：顶点流=buffer(0)、UBO=29（v/f 各一）、拆分流=1..27；索引缓冲走 drawIndexedPrimitives 实参不占参数表槽（R2 修正：28 槽语义作废） |
| draw | `pomRpeDrawIndexed(enc,prim,indexType,indexBuf,indexOff,count)` `pomRpeMultiDrawIndexedFull(enc,prim,indexType,indexBuf,int[] params,int count)` `pomRpeDrawIndexedFan(enc,indexBuf,fanBuf,...)` | drawIndexedPrimitives / 批量（Swift:1219-1248）/ fan 展开（:1303-1336） |
| clear 特例 | `pomCmdClearColorDepth(cb,colorTex,r,g,b,a,depthTex,depth,x,y,w,h)` | Swift:1338-1483 直借 |
| sync | `long pomSharedEventCreate(long dev)` `void pomEventSignal(long cb,long ev,long v)` `long pomEventValue(long ev)` `void pomEventWait(long ev,long v)` `long pomFenceCreate(long dev)` `pomRpeUpdateFence/WaitFence` | MTLSharedEvent / MTLFence（Swift:1571-1594 形态） |
| 呈现 | `long pomAttachLayer(long glfwWindow,int mode)`（0=replace view.layer/NO_API；1=addSublayer/共存） `void pomConfigureLayer(long layer,double w,double h,int presentMode)` `void pomLayerSetDisplaySync(long layer,int on)`（jboolean→int，JNI ABI 规范） `void pomPresent(long cb,long layer,long srcTex,long fence)` `void pomSetWatermark(int on)` | :1485-1511/:1513-1569 直借（presentMode 还原 MU `immediatePresentMode` 参数）；limitDisplayFPS→`pomLayerSetDisplaySync`；present pass 可叠加 watermark 角标（自有 pipeline，存活消歧标记） |
| 错误 | `int pomLastError()` `String pomLastErrorMessage()` | 线程局部错误槽 |

### E2a. P1c 契约补遗（draw 路径定稿）

**blendDescPacked 位布局**（pomRpsCreate 第 4 参，jlong）：

| 位段 | 含义 | 取值 |
|---|---|---|
| [0] | blendEnabled | 0/1 |
| [1:4] | srcRGB factor | MTLBlendFactor raw（0-14，CONSTANT_* 因子另有 encoder setBlendColor） |
| [5:8] | dstRGB factor | 同上 |
| [9:11] | color op | MTLBlendOperation raw（0-4） |
| [12:15] | srcAlpha factor | MTLBlendFactor raw |
| [16:19] | dstAlpha factor | 同上 |
| [20:22] | alpha op | MTLBlendOperation raw |
| [23:26] | writeMask | 契约层位序 red=1\|green=2\|blue=4\|alpha=8（全写=15；native 转译为 MTL ABGR raw 序） |
| [27] | present 哨兵 | **复审修订**：恒 1——全零组合（blend 关+全 ZERO+writeMask 0）真实可达；无哨兵则 packed==0 撞「0=直通默认」吞 writeMask（audit S-6） |

**VAO→vtxDesc 映射**（GL 语义→MTL）：GL `pointer`=属性在交错顶点内的字节偏移→MTL `attribute.offset`；GL `stride`=顶点字节宽→MTL `layout.stride`；`layout.offset=0`（buffer 绑定位移统一走 setVertexBuffer offset 参）；vanilla 顶点恒单 buffer → 全部 `bufferIndex=0`、单 layouts 项。GL type→MTLVertexFormat 照抄 MetalConversions.java:63-111（FLOAT→floatN、UBYTE_norm→uchar4Normalized、BYTE_norm→charN、SHORT 非归一→shortN+IPointer 整型属性）。enable/disable attrib → vtxDesc 变体 key 一员。

**pipeline key**（PomPipelineCache 键）：`(vfn, ffn, blendDescPacked, vtxDescHandle, colorFmt, depthFmt, stencilFmt)` 七元组——vtxDescHandle 由 (enabled attribs + 各 attrib {format,offset,stride,bufferIndex}) 指纹先查 vtxDesc 缓存再物化。

**encoder 生命周期**（P1c）：
- PresentLoop 每帧 `pomCmdBegin` 后 `enc=0`；首个 `_glDrawElements`/`_glDrawArrays` 懒开 pass：passDesc color0=当前 drawFbo 附件（FBO0→screenTex），loadAction=挂起 clear 物化 ? clear+清色 : load；depth 附件同规则。
- 后续 draw 复用同一 enc（pass 内多 draw 常态）；drawFbo 切换/挂起 blit → `pomEncEnd` 旧 enc + 新 pass。
- `flipFrame`：`pomEncEnd(enc≠0)` → `pomPresent(cb,layer,screenTex,fence)` → `pomCmdCommit`（编码顺序 = draw…→present blit→commit）。
- `PomFacade.currentEnc` = 当前 enc 句柄（0=无）——PomPrograms.flush UBO 下发与 draw 共用此口。

**index/type 映射**：GL_UNSIGNED_SHORT→MTLIndexType.UInt16(0)；GL_UNSIGNED_INT→UInt32(1)；GL_UNSIGNED_BYTE→P1c 拒绝+warn（vanilla AutoStorageIndexBuffer 只用 SHORT/INT；byte 晋级 UInt16 入 P1e）。索引缓冲走 `pomRpeDrawIndexed` 实参，不占参数表槽。

### E3. 命令编码模式

- **每帧一个 MTLCommandBuffer**（渲染线程独占）；`flipFrame` 时 present pass 后 `commit`。
- Pass 边界 = drawFbo 切换 / clear 物化 / blit 需求 / present。**任一时刻至多一个活跃 encoder**（Metal 硬约束）；切 pass 自动 `endEncoding`。
- 无 FBO 的裸绘制（理论）→ 绑定当前 drawFbo 兜底；无 drawFbo → 记 error。
- in-flight 深度 = 3（同 upstream），用第 N-2 帧 SharedEvent 值做 CPU 节流。

### E4. 完成回调/fence 选型

- **MTLSharedEvent** 为主：Embeddium GlFence/帧围栏（`createFence`→signal value=frameSeq；ClientWaitSync→`pomEventWait` 阻塞至 signaledValue≥v）、persistent map 写入可见性。
- `addCompletedHandler` **不进 JNI**（native block 回调 JVM 需 attach 线程，复杂度高）→ 帧 pacing 用 SharedEvent + native 等待线程或 Java 轮询 `pomEventValue`。
- `MTLFence` 仅 GPU 内排序（纹理上传后采样、跨 encoder 依赖，Swift update/waitFence 形态）。

### E5. 错误传播

- ABI 返回 `int` 状态码 / `0` 句柄；细节经线程局部 `pomLastError()`+`pomLastErrorMessage()` 取。
- Java 侧 `PomBridge` 包装在 `state()==READY` 前提下检查并抛 `PomNativeException`；`_getError` 影子吃最近的错误码后清零。

### E6. 线程模型

- **必须主线程**：`pomAttachLayer`、layer drawableSize/frame 变更（spike 与 MU 一致；内部 `Thread.isMainThread` 检查 + `DispatchQueue.main.sync` 兜底，借鉴 Swift:387-419 iOS 查找模式的精神）。
- **仅渲染线程**：除上述外全部 Metal 调用（JNI 从 RenderSystem render thread 进入；libpom 不做线程切换）。
- `pomEventWait` 可阻塞渲染线程（等价 glClientWaitSync 语义，可接受）。
- `glfwPollEvents` 保持原线程位置不动。

### E7. P2 增补约定（m1 起生效）

- **跨 JNI 范围先验惯例（P2-R1）**：每个新 ABI 入口的首行义务 = 对
  (offset,size,level,region) 做 Java 侧钳制/拒传+计数；Metal 校验失败=
  不可捕获 ObjC 异常=进程炸。已落点：texSubImage dst 对界、drawElements
  `irange` 双检查（fan 前后）、blit 尺寸对界、scissor 空域 skip、
  挂起上传 flush 再对界（orphan 后）。
- **哨兵口径表（P2-E1 权威位）**：native jlong `0`=未物化/失败；Java
  `-1`=永久失败哨兵（texCreate/materializeTex 返）；`dead` Stage=终态；
  负 id=内部名空间（screenTexId 等）。混用项见 p2-robustness-guide §5。
- **MSL 域锁**：PomShaderChain 编译目标 MSL 3.0（SPVC 30000，D25）。
- **pom.sync=1**（待实现）：cb commit 后 waitUntilCompleted 金标准慢路径
  开关——时序嫌疑排除器（ZINK_DEBUG=sync 范式，p2-debug-references §10）。

## F. Mekalus/Oculus 边界声明

**不在本期 SPI 范围**（P4 独立工程，先保证「在 Metal 环境下不炸」）：

- shaderpack 运行时（IncludeGraph/OptionSet/TransformPatcher 复用但 GLSL AST→MSL 链路另立）
- geometry shader（Metal 无 GS；mesh shader 模拟待评估）、tessellation（GL_PATCHES 接缝 mixin）
- compute dispatch / glMemoryBarrier / SSBO bindBufferBase / image load-store / per-drawbuffer blend iARB / DSA 三态 / NVX 显存信息（IrisRenderSystem ~80 方法全族）
- pass 图调度（colortex0-15 ping-pong FBO 池、deferred/composite 链、FullScreenQuad、depthtex 复用 MC 主 depth）
- mixin 88+ 项对 blaze3d 状态机的监听改写——**前提是 vanilla 渲染栈已先 Metal 化**

**必须给 Embeddium Metal 后端预留的三接缝**（PomRenderDevice 上以 override hook 形态）：

| 接缝 | 语义 | 挂点建议 |
|---|---|---|
| program-override | chunk 绘制时整体替换 program（IrisChunkShaderInterface 等价物接管 uniform/纹理） | `PomCommandList.beginTessellating` 返回的 drawList 暴露 `setProgramOverride(PomProgram)` |
| framebuffer-override | chunk pass 渲染目标改指 gbuffer FBO 而非主 RenderTarget | `PomRenderDevice` 暴露 `setFramebufferOverride(PomFramebuffer)`（对应 MixinShaderChunkRenderer 的 FBO 替换语义） |
| primitive-type-override | chunk 图元类型改写（GL_TRIANGLES→GL_PATCHES 等价物） | `PomTessellation` primitiveType 可变；Metal 侧映射到对应 MTLPrimitiveType 或 tess 模拟路径（待核实可行性） |

## G. 分期对照

> **本表分期为实施口径（唯一准绳）**；设计文档 §6 的 P0-P5 编号为历史参照，交叉关系：
> 本表 P0≈其 P0 中呈现子集、P1≈其 P0+P1+P2、P2≈其 P3、P3≈其 P4、P4=其 Non-Goal 后项、P5≈其 P5。

| SPI 组 | 分期 |
|---|---|
| 呈现层（attachLayer/configureLayer/present/帧循环 flipFrame/Window ctor 改写） | **P0 呈现/surface** ✅ 已验收（2026-10-26，端到端验收 15/15） |
| GlStateManager B1 光栅、B3 buffer/VAO、B6 顶点/drawElements、B7 查询（getString/Integer/Error/readPixels） | **P1 facade 后端** |
| B2 纹理组、B4 FBO 组、B5 shader 组（含 GLSL→MSL 编译链） | **P1 facade 后端** |
| RenderSystem B9 全部、GLX B10、对象级 B11（RenderTarget/VertexBuffer/VertexFormat/ShaderInstance/Uniform/NativeImage/AutoStorageIndexBuffer） | **P1 facade 后端** |
| §C 死角中必需项（clip-z、fan、FBO 分离、纹理单元、scissor、clear 物化、polygonOffset、裸指针、luminance、stencil、constant blend） | **P1 facade 后端**（随所属组落地） |
| §C 中可选项（glDrawPixels、copyTexSubImage、renderbuffer、polygonMode） | **P3 兼容面**（`_blitFrameBuffer` 本身=P1 必需，仅「带格式转换/缩放的扩展场景」延后至此） |
| Embeddium D1-D4 全表（RenderDevice/CommandList/DrawCommandList/9 泄漏点） | **P2 Embeddium 后端** |
| T2/T3 mod 直调面适配/隔离（mod GL 直调面清单）、TimerQuery/GlDebug 真实现 | **P3 兼容面** |
| Mekalus/Oculus Metal 化（§F 全部 + 三接缝的实际消费） | **P4 Oculus** |
| 回退链（-Dpom.backend=gl|metal）、诊断、multiDraw 批量化、transient 池、MTLCounter 真 query、文档收尾 | **P5 打磨** |

## 附：已核验的关键上游引用（本次抽样亲验）

- `vendor/metallum/.../MetalConversions.java`：pixelFormat :13-61、vertexFormat :63-111、blendFactor :113-131（CONSTANT_*→BlendColor/Alpha）、blendOperation :133-141、compareFunction :143-154、primitiveType :156-166（FAN→Triangle+重索引注释 :163）、indexType :182-184、colorWriteMask :186-193、resourceOptions :195-197。
- `vendor/MetalUniversal/.../mtl/`：27 类中 11 个 `.from()/.of()`（MTLPixelFormat.java:75-122、MTLPrimitiveType.java:21-30 含 TriangleFan(5L):13、MTLVertexFormat/MTLBlendFactor/MTLBlendOperation/MTLCompareFunction/MTLIndexType/MTLColorWriteMask/MTLSamplerMinMagFilter/MTLSamplerAddressMode/MTLResourceOptions）。
- `vendor/MetalUniversal/.../MetallumNative.swift`：fan 展开 :334-378+:1303-1336、multiDrawIndexedFull :1219-1248、clear 双路径 :1338-1483、configure_layer :1485-1511、present :1513-1569、fence :1571-1594。
- `vendor/MetalUniversal/.../MetalRenderPass.java`：fan×multiDraw/indirect 拒绝 :237-239,265-267；`MetalGpuQueryPool.java:11-49` CPU query 池。
- `vendor/embeddium/.../gl/device/`：RenderDevice.java:6-25（GLCapabilities 泄漏 :4,22）、CommandList.java:13-54、DrawCommandList.java:5-16、GLRenderDevice.java（multiDraw :270-279、mapBuffer 校验 :164-188、fence :229-231）、MultiDrawBatch.java:13-15。
- `vendor/embeddium` 泄漏点核验：GlBuffer.java:10、GlVertexArray.java:13、GlAbstractTessellation.java:28-34、ChunkShaderInterface.java:48-53、TerrainRenderPass.java:61-68、MinecraftClientMixin.java:69-84、WindowMixin.java:61,79-91。
