# -Dpom.* 运行时参数速查

> flag（菜单化路线）：本表是将来游戏内设置界面的字段清单基线——
> 模式/后端类属启动期开关（菜单只读展示）；显示/遥测类可热切
> （colorspace/hot/watermark 均运行时生效），适合做菜单滑块；
> 取证类维持文件触发器不进菜单。

单一解析点在 `mod/src/main/java/com/pixelonmetal/PomConfig.java`；下列少数直读
`System.getProperty` 的项已注明消费点。`prod 启动脚本 --jvm-arg=-Dpom.x=v`
透传（注意必须 `=` 连写，`-D` 前缀会被 argparse 当 flag）。

## 模式/后端

| 参数 | 取值 | 默认 | 说明 |
|---|---|---|---|
| `pom.backend` | `gl`\|`metal` | `metal` | `gl` = 全部 mixin 拒注，vanilla GL 直通（对照实例用） |
| `pom.gl` | `keep`\|`noapi` | `keep` | `noapi` = GLFW_NO_API 窗口，GL 上下文不存在；`keep` 共存 |
| `pom.gl.compatctx` | `0` 关 | 开 | GL compat 直调面兜底（严格验证模式才关） |
| `pom.compat.embeddium` | `on`\|`off`\|`auto` | `auto` | auto=探测 Embeddium 在场才注入 compat 组；off 强制拒注 |
| `pom.merge` | `0` 关 | 开 | L2v2 merge 急停（回退 BVN 原路） |
| `pom.l3b` | `1` 开 | 关 | L3b 双代际判净键（worldGen+viewGen），命中跳 3×n 内容哈希；shaderpack 在场自动失效 |
| `pom.flwguard` | `warn`\|`off`\|`strict` | `warn` | Flywheel 防护：strict 世界加载即拒 |

## 显示/色域

| 参数 | 取值 | 默认 | 说明 |
|---|---|---|---|
| `pom.colorspace` | `srgb`\|`p3` | 不设=nil | CAMetalLayer.colorspace：srgb=显式 sRGB（色度正确）；p3=DisplayP3（复现 vanilla GL 在广色域屏未管理内容的过饱和观感） |
| `pom.mtlhud` | `1` | 关 | Metal HUD 层（MTLHUD_ENABLED env） |

## 遥测/取证

| 参数 | 取值 | 默认 | 说明 |
|---|---|---|---|
| `pom.hot` | `1` | 关 | PomHot 热点计数（关时埋点=一次 volatile boolean 判断）。周期行 `POM_FR`/`POM_WT`/`POM_HOT`；累计量走 STATSDUMP_ME |
| `pom.hot.period` | 帧数 | 600 | PomHot 报告间隔 |
| `pom.selftest` | `1` | prod 关 | attach 后跑 PomSelfTest |
| `pom.watermark` | `1` | 关 | present pass 角落 32×32 水印（Metal 在场证据） |
| `pom.mtldebug` | `1` | 关 | Metal 调试层/校验 |
| `pom.deltrace` | `1` | 关 | I-5 删除调用者取证（WARN+栈帧/次，上限 600；流式删载期是真成本） |
| `pom.sync` | `1` | 关 | 金标准慢路径：每帧 commit 后等信号（时序嫌疑排除器） |
| `pom.attach.fail` | `1` | 关 | 阴性对照：attach 返回失败验证检测链 |
| `pom.mtlbudget.mb` | MB | 0 | MTL 分配预算（0=关闭；超预算显式拒绝→可诊断） |
| `pom.natives.dir` | 目录 | — | libpom.dylib 覆写目录 |

## 程序化运行/截图

| 参数 | 取值 | 默认 | 说明 |
|---|---|---|---|
| `pom.exitafter` | 帧数 | 0 | 第 N 帧后 `Minecraft.stop()`（程序化验收；0=不限，仅有人在场） |
| `pom.allchangedat` | 帧数 | — | 第 N 帧 `levelRenderer.allChanged()`（I-5 复现钩） |
| `pom.dumpframes` | N | 0 | 每 N 帧 `pomDebugDumpTex` → `pom-dump/` |
| `pom.golden` | `1` 或帧偏移表 | 关 | 世界就绪帧+偏移逐点 dump `golden-f*.png`（`=1` 即 `0,120,1200`）；同点位重跑 diff = 像素级回归 |
| `pom.gputrace` | 帧数 | 0 | 第 N 帧起捕获 120 帧 → `pom-dump/capture.gputrace` |
| `pom.capture` | `1` | 关 | Metal capture 使能 |
| `pom.film` | `1` | 关 | film 录制路径 |
| `pom.guidumptex` | `1` | 关 | guidump 帧内每唯一绑定纹理落 `texdump-<glid>-<WxH>.png` |

## 文件触发器（`pom-dump/` 目录，存在即消费并删除）

| 文件 | 效果 |
|---|---|
| `STATSDUMP_ME` | `PomStats.dump()` + `PomHot.dump()` 当场全量落日志（exitafter 0 拿不到 exit dump 的补齐通道；30 帧轮询） |
| `GUIDUMP_ME` | 帧内全量 draw → `guidump-<frame>.log` + `annotated-<frame>.png` |
| `CAPTURE_ME` | 触发 gputrace 捕获 |

## 版本判别三通道

jar manifest `Implementation-Version`、`pom-build.properties`、运行日志
`POM_STATE:POM_BUILD sha=<commit>`。mods/ 内禁留第二个 `pixelonmetal*.jar`。
