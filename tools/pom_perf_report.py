#!/usr/bin/env python3
"""POM 性能报告：对 pom-run 日志做结构化消化——LOADPHASE 时间线 /
POM_WT wall-time 分段 / FT 分位 / HB 内存·draw·GPU / 健康面 / 缓存章。

I-30 判读面直接对应分段汇总：
  提交端  cmdB(建cb) cmt(提交) evtW(等event) pres(呈现)
  编码端  encB/encE setP setD setV pushTex uboF dEnc dBvn
  旁路    fanX(扇形展开) upFl(上传flush) blB/blC(blit)
cmdB/cmt/evtW/pres 占比高 → 提交端 stall；dEnc/pushTex 高 → 编码密度；
GUI 回退场景看 dEnc@N：次/帧不变而 ms/帧涨=单价涨，次/帧涨=draw 数涨。

用法: uv run tools/pom_perf_report.py LOG [--json] [--top N]
日志缺某遥测时对应段标注「无」并提示所需旗标，不误报零值。
"""
import argparse, json, re, sys, os

# ---- 行格式（与 PomState/PomHot 发射端对齐）----
# [..] [pixelonmetal] POM_STATE:<NAME> <kv> t=<ms>
# t= 锚点须前置空白——裸 \st= 会误配 "direct=" 内的 t=（HB 体截断）
ST_RE   = re.compile(r"POM_STATE:(\w+)\s*(.*?)\s+t=(\d+)")
WT_RE   = re.compile(r"POM_WT f=(\d+) wt\{\{?([^}]*)\}")  # {{? 兼容旧双括号发射
FR_RE   = re.compile(r"POM_FR f=(\d+) /frame\{([^}]*)\}")
FRKV_RE = re.compile(r"(\w+)=([\d.]+)")
HOT_RE  = re.compile(r"POM_HOT f=(\d+) top20\{\{?([^}]*)\}")
WTKV_RE = re.compile(r"([^,=]+)=([\d.]+)@([\d.]+)")
HOTKV_RE= re.compile(r"([^,=]+)=(-?\d+)(?:/(-?\d+))?")
SEG_RE  = re.compile(r"\b([A-Za-z]{1,4})\{([^}]*)\}")
KV_RE   = re.compile(r"([^\s,=]+)=(-?\d+)")  # 键不容空白——防跨字段吞前导空格
STALL_RE= re.compile(r"FRAME_STALL ([\d.]+)ms frame=(\d+) (\w+)")
FAIL_RE = re.compile(
    r"POM_STATE:\w*_FAIL|ATTACH_FAIL|FATAL ERROR|hs_err_pid|SIGSEGV|SIGABRT")

# I-30 分段名→桶（与 PomDrawEngine/PomPresentLoop 插桩点名一致）
BUCKETS = {
    "提交端": ("cmdB", "cmt", "evtW", "pres"),
    "编码端": ("encB", "encE", "setP", "setD", "setV",
               "pushTex", "uboF", "dEnc", "dBvn"),
    "旁路":   ("fanX", "upFl", "blB", "blC"),
}


def parse(path):
    st, wt, fr, hot, stalls, fails = [], [], [], [], [], []
    with open(path, errors="ignore") as f:
        for ln in f:
            m = ST_RE.search(ln)
            if m:
                st.append((m.group(1), m.group(2).strip(), int(m.group(3))))
                continue
            m = FR_RE.search(ln)
            if m:
                fr.append((int(m.group(1)),
                           {k: float(v) for k, v
                            in FRKV_RE.findall(m.group(2))}))
                continue
            m = WT_RE.search(ln)
            if m:
                wt.append((int(m.group(1)),
                           {k: (float(ms), float(n)) for k, ms, n
                            in WTKV_RE.findall(m.group(2))}))
                continue
            m = HOT_RE.search(ln)
            if m:
                hot.append((int(m.group(1)),
                            {k: (int(d), int(t) if t else -1)
                             for k, d, t in HOTKV_RE.findall(m.group(2))}))
                continue
            m = STALL_RE.search(ln)
            if m:
                stalls.append((float(m.group(1)), int(m.group(2)),
                               m.group(3)))
                continue
            if FAIL_RE.search(ln):
                fails.append(ln.strip())
    return {"st": st, "wt": wt, "fr": fr, "hot": hot, "stalls": stalls,
            "fails": fails}


def st_kv(body):
    """HB 行体 → 扁平 dict（顶层 k=v + {seg} 段并入 seg.key）。"""
    out = {}
    for k, v in KV_RE.findall(body):
        out[k] = int(v)
    for name, seg in SEG_RE.findall(body):
        for k, v in KV_RE.findall(seg):
            out[f"{name}.{k}"] = int(v)
    g = re.search(r"gpu=([\d.]+)/([\d.]+)ms", body)
    if g:
        out["gpu.cur"], out["gpu.max"] = float(g.group(1)), float(g.group(2))
    return out


def report(d, top):
    r = []
    p = r.append
    st, wt, fr, hot, stalls, fails = \
        d["st"], d["wt"], d["fr"], d["hot"], d["stalls"], d["fails"]

    # ---- 会话章 ----
    p("=== 会话 ===")
    sha = next((b.split("sha=")[1] for n, b, _ in st
                if n == "POM_BUILD" and "sha=" in b), None)
    p(f"  build   : {sha or '?'}")
    for name in ("BRIDGE_OK", "LAYER_CONFIGURED", "FIRST_FRAME", "DRAW_FAN"):
        row = next(((n, b, t) for n, b, t in st if n == name), None)
        if row:
            p(f"  {name:<15}: t={row[2]}ms {row[1][:60]}")
    ctx = next((n for n, _, _ in st
                if n in ("NO_GL_CONTEXT", "GL_CTX_PRESENT")), None)
    if ctx:
        p(f"  GL ctx  : {ctx}")
    if st:
        p(f"  运行跨度: t={st[-1][2]}ms")

    # ---- LOADPHASE ----
    lp = [(b, t) for n, b, t in st if n == "LOADPHASE"]
    p("\n=== LOADPHASE 加载时间线 ===")
    if not lp:
        p("  无（旧版部署件——需 ≥1d93136 的加载钩子）")
    else:
        i, rid = 0, 0
        while i < len(lp):
            b, t = lp[i]
            if b.startswith("start"):
                rid += 1
                reason = (re.search(r"reason=(\w+)", b) or [None, "?"])[1]
                nlis = (re.search(r"n=(\d+)", b) or [None, "?"])[1]
                progs, done_t, rec = [], None, 0
                j = i + 1
                while j < len(lp) and not lp[j][0].startswith("start"):
                    bj, tj = lp[j]
                    if bj.startswith("prog="):
                        progs.append((bj, tj))
                    elif bj == "done":
                        done_t = tj
                    elif bj.startswith("recover"):
                        rec += 1
                    j += 1
                p(f"  reload#{rid} {reason} n={nlis} t={t}ms"
                  + (f" → done t={done_t}ms (+{done_t - t}ms)"
                     if done_t else " → 未见 done"))
                if progs:
                    p(f"    prog 标记 {len(progs)} 发 "
                      f"{progs[0][0]}@{progs[0][1]}ms … "
                      f"{progs[-1][0]}@{progs[-1][1]}ms")
                if rec:
                    p(f"    recover ×{rec}")
                i = j
            else:
                i += 1

    # ---- FT 分位 ----
    fts = [(b, t) for n, b, t in st if n == "FT"]
    p("\n=== FT 帧时分位 ===")
    if not fts:
        p("  无 FT 遥测")
    else:
        rows = []
        for b, t in fts:
            m = re.search(r"p50=([\d.]+)ms p99=([\d.]+)ms "
                          r"1%low=([\d.]+)fps n=(\d+)", b)
            if m:
                rows.append((t,) + tuple(float(x) for x in m.groups()))
        if rows:
            p50s = [r_[1] for r_ in rows]
            p(f"  采样 {len(rows)} 点 | p50 范围 "
              f"{min(p50s):.1f}–{max(p50s):.1f}ms")
            for t_, p50, p99, low, n_ in rows[-6:]:
                p(f"    t={t_:>7}ms p50={p50:5.1f}ms p99={p99:5.1f}ms"
                  f" 1%low={low:4.0f}fps n={int(n_)}")

    # ---- POM_WT wall-time 分段 ----
    p("\n=== POM_WT wall-time（-Dpom.hot=1）===")
    if not wt:
        p("  无（需 -Dpom.hot=1；该日志未开热点采样）")
    else:
        agg, cnt = {}, {}
        for _, sites in wt:
            for k, (ms, n_) in sites.items():
                agg[k] = agg.get(k, 0.0) + ms
                cnt[k] = cnt.get(k, 0) + 1
        total = sum(agg.values()) or 1.0
        p(f"  报告周期 {len(wt)} 发 | 已插桩站点 {len(agg)} 个")
        p("  -- 分桶（ms/帧均值，占比）--")
        for name, keys in BUCKETS.items():
            s = sum(agg.get(k, 0.0) for k in keys)
            p(f"  {name:<5}: {s / len(wt):7.3f}ms/帧  {s / total * 100:5.1f}%"
              + ("" if s else "（站点缺席）"))
        p("  -- top 站点 --")
        for k, s in sorted(agg.items(), key=lambda x: -x[1])[:top]:
            p(f"  {k:<8}: {s / len(wt):7.3f}ms/帧  "
              f"{s / total * 100:5.1f}%  ({cnt[k]} 期在列)")

    # ---- POM_FR 帧级密度（批量化决策主读数）----
    p("\n=== POM_FR 帧级密度 ===")
    if not fr:
        p("  无")
    else:
        keys = ("draw", "encRe", "pipeSw", "texBind", "uboFlush")
        p(f"  周期 {len(fr)} 发 | 近期 5 点 + 全程峰值:")
        hdr = " ".join(f"{k:>9}" for k in keys)
        p(f"    {'frame':>7} {hdr}")
        for f_, kv in fr[-5:]:
            p(f"    {f_:>7} "
              + " ".join(f"{kv.get(k, 0):9.2f}" for k in keys))
        mx = " ".join(f"{k}={max(kv.get(k, 0) for _, kv in fr):.2f}"
                      for k in keys)
        p(f"    {'峰值':>7} {mx}")

    # ---- POM_HOT 计数 ----
    p("\n=== POM_HOT 计数 ===")
    if not hot:
        p("  无")
    else:
        agg = {}
        for _, sites in hot:
            for k, (d_, _t) in sites.items():
                agg[k] = agg.get(k, 0) + d_
        tops = ", ".join(f"{k}={v}" for k, v in
                         sorted(agg.items(), key=lambda x: -x[1])[:top])
        p(f"  周期 {len(hot)} 发 | top{top}: {tops}")

    # ---- HB 摘要 ----
    hbs = [(st_kv(b), t) for n, b, t in st if n == "HB"]
    p("\n=== HB 遥测 ===")
    if not hbs:
        p("  无 HB")
    else:
        w0 = next(((h, t) for h, t in hbs
                   if h.get("ck.batch", 0) > 0), None)
        last, lt = hbs[-1]
        if w0:
            h0, t0v = w0
            dt = max(1, lt - t0v) / 1000.0
            p(f"  入世界锚: frame={h0['frame']} → 末 frame={last['frame']}"
              f"  Δt={lt - t0v}ms")
            p(f"  ck.batch {h0.get('ck.batch', 0):,} → "
              f"{last.get('ck.batch', 0):,}  "
              f"ck.draw {h0.get('ck.draw', 0):,} → {last.get('ck.draw', 0):,}"
              f"  (~{int((last.get('ck.draw', 0) - h0.get('ck.draw', 0)) / dt):,}/s)")
        else:
            p(f"  未入世界（末 HB frame={last['frame']}）")
        p(f"  mtl={last.get('mtl', '?')}M heap={last.get('heap', '?')}M"
          f" direct={last.get('direct', '?')}M"
          f" nB.b={last.get('nB.b', '?')}M nB.t={last.get('nB.t', '?')}M")
        p(f"  mB: tex={last.get('mB.t', '?')}M gl={last.get('mB.g', '?')}M"
          f" buf={last.get('mB.b', '?')}M staging={last.get('mB.s', '?')}M")
        # P2d staging 判据读数：相邻 HB 的最大单步跳变（reload 波签名）
        jumps = []
        for key in ("mtl", "mB.s", "mB.t"):
            best = None
            for (h0, t0v), (h1, t1v) in zip(hbs, hbs[1:]):
                a_, b_ = h0.get(key), h1.get(key)
                if a_ is None or b_ is None:
                    continue
                d_ = b_ - a_
                if best is None or d_ > best[0]:
                    best = (d_, h0["frame"], h1["frame"], a_, b_)
            if best and best[0] > 0:
                jumps.append(f"{key} +{best[0]}M "
                             f"(f{best[1]}→f{best[2]}: {best[3]}→{best[4]}M)")
        if jumps:
            p(f"  最大单步跳变: {' | '.join(jumps)}")
        p(f"  gpu cur={last.get('gpu.cur', '?')}ms"
          f" max={last.get('gpu.max', '?')}ms cbE={last.get('cbE', '?')}"
          f" up.g(stageFail)={last.get('up.g', '?')}"
          f" up.r={last.get('up.r', '?')}")

    # ---- 健康/缓存 ----
    p("\n=== 健康面 ===")
    p(f"  FRAME_STALL : {len(stalls)}"
      + (f"（world={sum(1 for _, _, k in stalls if k == 'world')} "
         f"loading={sum(1 for _, _, k in stalls if k == 'loading')}）"
         if stalls else ""))
    cbe = sum(1 for n, b, _ in st
              if n == "CB_ERR" and not b.startswith("n=0"))
    perr = [(b, t) for n, b, t in st
            if n == "PRES_ERR" and "code=61" not in b]
    p(f"  CB_ERR(>0)  : {cbe} | PRES_ERR(非61): {len(perr)}"
      + (f" → {perr[0][0][:70]}" if perr else ""))
    p(f"  致命行      : {len(fails)}"
      + (f" → {fails[0][:70]}" if fails else ""))
    nb = sum(1 for n, _, _ in st if n == "SHADER_BUILD")
    ba = [b for n, b, _ in st if n == "BINARCHIVE"]
    p(f"  SHADER_BUILD: {nb} 次 | BINARCHIVE: {len(ba)} 行"
      + (f"（{ba[0][:60]}）" if ba else ""))
    return "\n".join(r)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("log")
    ap.add_argument("--json", action="store_true", help="结构化输出")
    ap.add_argument("--top", type=int, default=10)
    a = ap.parse_args()
    if not os.path.exists(a.log):
        print(f"[perf] 日志不存在: {a.log}", file=sys.stderr)
        return 2
    d = parse(a.log)
    if a.json:
        slim = {"marks": len(d["st"]), "wt_periods": len(d["wt"]),
                "stalls": len(d["stalls"]), "fails": d["fails"][:10]}
        print(json.dumps(slim, ensure_ascii=False, indent=1))
    else:
        print(report(d, a.top))
    return 0


if __name__ == "__main__":
    sys.exit(main())
