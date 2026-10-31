#!/usr/bin/env python3
"""扫描 mod jar 的 GL/窗口系统直调面。

对 mods/ 目录内每个 jar，逐 .class 字节流检索常量池中的字符串引用：
  - org/lwjgl/opengl/*      → T2 硬直调（需逐一处理）
  - org/lwjgl/glfw/*        → GLFW 直调（窗口/输入面）
  - com/mojang/blaze3d/*    → facade 调用方（替换 GlStateManager/RenderSystem 即覆盖）
  - me/jellysquid / embeddium / oculus / flywheel 等 → 已知渲染器标记
jar 内嵌 jar（JarJar）递归一层扫描。

用法：uv run tools/scan_mod_gl.py [mods_dir] > 输出 CSV
"""
import sys, zipfile, io, csv, re
from pathlib import Path

PATTERNS = {
    "lwjgl_opengl": b"org/lwjgl/opengl",
    "lwjgl_glfw":   b"org/lwjgl/glfw",
    "lwjgl_sdl":    b"org/lwjgl/sdl",
    "lwjgl_vulkan": b"org/lwjgl/vulkan",
    "blaze3d":      b"com/mojang/blaze3d",
    "gl_direct":    re.compile(rb"GL(?:11|12|13|14|15|20|21|30|31|32|33|40|41|42|43|44|45|46)C?\."),
    "renderers":    re.compile(rb"(me/jellysquid|embeddium|oculus|iris|flywheel|jellysquid)"),
}

def scan_jar(data: bytes):
    hits = {k: set() for k in PATTERNS}
    try:
        z = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        return hits, 0
    nclasses = 0
    for name in z.namelist():
        if name.endswith(".class"):
            nclasses += 1
            try:
                blob = z.read(name)
            except Exception:
                continue
            for k, pat in PATTERNS.items():
                if k in ("gl_direct", "renderers"):
                    if pat.search(blob):
                        hits[k].add(name)
                elif pat in blob:
                    hits[k].add(name)
        elif name.endswith(".jar"):  # JarJar 内嵌
            try:
                sub, _n = scan_jar(z.read(name))
                for k in hits: hits[k] |= sub[k]
            except Exception:
                pass
    return hits, nclasses

def main():
    mods = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("mods")
    rows = []
    for jar in sorted(mods.glob("*.jar")):
        try:
            hits, ncls = scan_jar(jar.read_bytes())
        except Exception as e:
            rows.append([jar.name, "ERR:"+str(e), 0, "", "", "", "", "", ""])
            continue
        tier = "T0"
        if hits["blaze3d"]: tier = "T1"
        if hits["lwjgl_opengl"] or hits["lwjgl_glfw"] or hits["lwjgl_vulkan"] or hits["gl_direct"]:
            tier = "T2"
        if hits["renderers"]: tier = "T3-renderer"
        rows.append([
            jar.name, tier, ncls,
            len(hits["lwjgl_opengl"]), len(hits["lwjgl_glfw"]),
            len(hits["lwjgl_vulkan"]), len(hits["gl_direct"]),
            len(hits["blaze3d"]), len(hits["renderers"]),
        ])
    w = csv.writer(sys.stdout)
    w.writerow(["jar", "tier", "classes", "lwjgl_opengl", "lwjgl_glfw",
                "lwjgl_vulkan", "gl_direct", "blaze3d_refs", "renderer_refs"])
    w.writerows(rows)

if __name__ == "__main__":
    main()
