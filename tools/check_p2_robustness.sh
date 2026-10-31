#!/usr/bin/env bash
# P2 robustness 高优治理项源码存在性审计（docs/research/p2-robustness-guide.md
# §C/§M/§R/§T/§E 共 14 项）。每项打印 [IMPL] 已实现 / [GAP] 未实现 +
# file:line 证据；只读不改，退出码恒 0（报告工具而非 CI 门）。
#
# 定位：JUnit（:mod:test）只能覆盖桥前纯逻辑；JNI 门控件（drawElements
# irange、flush 再对界、native stride 展开等）与文档落点由本脚本补静态
# 证据。语义正确性仍以实机验收为准。
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
J="$ROOT/mod/src/main/java/com/pixelonmetal"
S="$ROOT/mod/src/main/swift"
D="$ROOT/docs"
PASS=0; GAP=0

v_impl() { PASS=$((PASS+1)); printf '%-5s [IMPL] %s\n' "$1" "$2"; }
v_gap()  { GAP=$((GAP+1));  printf '%-5s [GAP ] %s\n' "$1" "$2"; }
ev()     { local pat="$1"; shift; grep -rEn "$pat" "$@" 2>/dev/null | head -4 | sed "s|$ROOT/||;s/^/          /"; }

echo "== P2 robustness 高优项审计（$(basename "$ROOT")）=="

# ---------- C1：stencil/MRT 半接线收口 ----------
# (a) 路径已落：pomPassSetStencil ABI + openPass 双挂 + DS→260 物化。
# (b) 降级已撤——残留 stencilDropped 或 260 无 ABI 皆视为半接线回归。
if grep -q 'pomPassSetStencil' "$J"/bridge/PomBridge.java \
   && grep -q 'pomPassSetStencil' "$J"/facade/PomDrawEngine.java \
   && grep -q 'internal == 34041 || internal == 35056 || internal == 36013' "$J/facade/PomFacade.java" \
   && grep -q 'return 260' "$J/facade/PomFacade.java" \
   && ! grep -q 'stencilDropped' "$J/facade/PomFacade.java"; then
  v_impl "C1" "a 路径：DS→260 + pomPassSetStencil 双挂（stencil 全接线）"
else
  v_gap "C1" "stencil 接线链不完整——ABI/pass/格式三件套核对"
fi
ev 'pomPassSetStencil|34041 \|\| internal|resolveStencil' \
  "$J/facade/PomDrawEngine.java" "$J/facade/PomFacade.java" "$J/bridge/PomBridge.java"

# ---------- C2：sentTex 键升维 ----------
# 键仍是 long[] handle 裸值（PomDrawEngine:51），release 路径无失效广播。
if grep -q 'sentTex = new long\[' "$J/facade/PomDrawEngine.java" \
   && ! grep -rEn 'sentTex' "$J/backend/PomTexture.java" "$J/backend/PomTextureRegistry.java" >/dev/null; then
  v_gap "C2" "sentTex 仍 handle 裸键，release 无失效广播（ABA 窗口敞开）"
else
  v_impl "C2" "sentTex 已升维或挂失效通道"
fi
ev 'sentTex' "$J/facade/PomDrawEngine.java"

# ---------- C3/R2：stride=0 展开 ----------
# buildDesc 原样透传 a.stride；native lay.stride=Int(stride) 不展开。
if grep -q 'groupStride\[g\] = a.stride' "$J/backend/PomVertexArray.java" \
   && ! grep -q 'a.stride == 0' "$J/backend/PomVertexArray.java" \
   && grep -q 'lay.stride = Int(stride)' "$S/pipeline.swift"; then
  v_gap "C3/R2" "stride=0 原样透传（GL 紧密打包 vs Metal 常量取数语义相反）"
else
  v_impl "C3/R2" "stride=0 已按 size*elemSize 展开"
fi
ev 'groupStride\[g\] = a.stride|lay.stride = Int\(stride\)' $J/backend/PomVertexArray.java $S/pipeline.swift

# ---------- M1：pending 对象代数/再对界 ----------
# 实现为「flush 时再对界」变体（uploadStale 计数），非记录代数戳。
if grep -q 'uploadStale' "$J/backend/PomUploadQueue.java" \
   && grep -q 't.width() >> p.level' "$J/backend/PomUploadQueue.java"; then
  v_impl "M1" "flush 再对界变体已落（tex dims + buf dstCap 双路 uploadStale）"
else
  v_gap "M1" "pending orphan 失效未接"
fi
ev 'uploadStale|width\(\) >> p.level' "$J/backend/PomUploadQueue.java"

# ---------- M2：zeroReadback 边界 ----------
# 两个 readback 点都按调用方 (format,type,level) 求尺寸；旧恒 4Bpp 式应消失。
if grep -q 'Math.max(1, d\[0\] >> lv)' "$J/mixin/GlStateManagerMixin.java" \
   && grep -q 'w \* h \* PomFacade.glFormatBytes(format, type)' "$J/mixin/GlStateManagerMixin.java" \
   && ! grep -qE 'd\[0\] \* d\[1\] \* 4|w \* h \* 4\b' "$J/mixin/GlStateManagerMixin.java"; then
  v_impl "M2" "getTexImage/readPixels 按 (format,type,level) 求实需 memset"
else
  v_gap "M2" "readback 尺寸口径仍是旧恒值"
fi
ev 'glFormatBytes\(format, type\)|d\[0\] >> lv' "$J/mixin/GlStateManagerMixin.java"

# ---------- M3：skip 参数钳制 ----------
if grep -q 'Math.max(0, unpackRowLength)' "$J/facade/PomFacade.java" \
   && grep -q 'rl > 0 && rl < w' "$J/facade/PomFacade.java"; then
  v_impl "M3" "负值钳 0 + rowLength∈(0,w) 拒传（uploadReject）"
else
  v_gap "M3" "pixelStore skip 无钳制"
fi
ev 'Math.max\(0, unpack|rl > 0 && rl < w' "$J/facade/PomFacade.java"

# ---------- R1：跨 JNI 范围校验横切件 ----------
r1=0
grep -q 'level >= mipCap' "$J/facade/PomFacade.java" \
  && grep -q 'skip("irange")' "$J/facade/PomDrawEngine.java" \
  && grep -q 'dstOff + size > dstSize' "$J/backend/PomUploadQueue.java" \
  && grep -q 'sw <= 0 || sh <= 0' "$J/facade/PomDrawEngine.java" \
  && grep -q 'fanRange' "$J/facade/PomDrawEngine.java" \
  && r1=1
if [ "$r1" = 1 ]; then
  v_impl "R1" "texSubImage/drawElements/blit/scissor/fan 五处先验全落"
else
  v_gap "R1" "先验点不全——逐项核对下方证据"
fi
ev 'level >= mipCap|irange|dstOff \+ size > dstSize|sw <= 0 \|\| sh <= 0|fanRange' \
  $J/facade/PomFacade.java $J/facade/PomDrawEngine.java $J/backend/PomUploadQueue.java

# ---------- R3：上传格式 canonical 类校验 ----------
if grep -q 'bpp != dstBpp' "$J/facade/PomFacade.java" \
   && ! grep -rEiq 'canonical|formatClass|format_family' "$J/facade/PomFacade.java"; then
  v_gap "R3" "仍只比字节数不比语义（BGRA→rgba8 静默换序通道在）"
else
  v_impl "R3" "canonical 类校验已接"
fi
ev 'bpp != dstBpp' "$J/facade/PomFacade.java"

# ---------- T1：线程契约哨兵 ----------
if grep -rEq 'isOnRenderThread|onRenderThread|renderThread' "$J"/facade "$J"/backend "$J"/shader 2>/dev/null; then
  v_impl "T1" "渲染线程判定已接"
else
  v_gap "T1" "facade/engine/programs 入口无线程哨兵（跨线程调用=静默撕裂）"
fi

# ---------- T2：物化两步原子化 ----------
# TEXTURES/BUFFERS replace 仍是裸 put+release（非 compute 原子）。
if grep -rEn 'ConcurrentHashMap.*compute|compute\(' "$J/backend/PomTextureRegistry.java" "$J/backend/PomBufferRegistry.java" >/dev/null; then
  v_impl "T2" "resolve→replace 已 compute 化"
else
  v_gap "T2" "resolve→replace 三步非原子（worker 触达面未封）"
fi
ev 'replace\(PomTexture|replace\(PomBuffer' $J/backend/PomTextureRegistry.java $J/backend/PomBufferRegistry.java

# ---------- E1：哨兵口径表落 SPI_MAP ----------
if grep -q '哨兵口径表' "$D/SPI_MAP.md"; then
  v_impl "E1" "0/-1/dead/负 id 口径表已落 SPI_MAP §E7"
else
  v_gap "E1" "SPI_MAP 无哨兵口径表"
fi
grep -n '哨兵口径表' "$D/SPI_MAP.md" | sed "s|$ROOT/||;s/^/          /"

# ---------- E2：失败路径错误槽转储惯例 ----------
e2=$(grep -rEc 'markKV\("[A-Z_]*FAIL' "$J" 2>/dev/null | awk -F: '{s+=$2} END {print s}')
e2err=$(grep -rl 'pomLastErrorMessage' "$J" 2>/dev/null | wc -l | tr -d ' ')
if [ "${e2:-0}" -ge 8 ] && [ "${e2err:-0}" -ge 6 ]; then
  v_impl "E2" "markKV(*_FAIL[,pomLastErrorMessage]) 惯例在 ${e2} 处落地"
else
  v_gap "E2" "*Fail 错误槽转储点不足（FAIL=${e2:-0} lastErr 文件=${e2err:-0}）"
fi
grep -rEn 'markKV\("[A-Z_]*FAIL[^"]*",\s*PomBridge.pomLastErrorMessage\(\)' "$J" 2>/dev/null \
  | head -4 | sed "s|$ROOT/||;s/^/          /"

echo "== 汇总：IMPL=$PASS GAP=$GAP（GAP=未实现项，需排期而非缺陷）=="
exit 0
