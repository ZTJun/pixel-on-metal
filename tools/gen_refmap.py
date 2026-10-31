#!/usr/bin/env python3
# pixel-on-metal：手工 mixin refmap 生成器（MixinGradle 0.7 不喂 FG6 AP 的替代）。
# 输入：mod/build/createMcpToSrg/output.tsrg（mojmap→SRG）
#       mod/src/main/java/com/pixelonmetal/mixin/**/*.java
# 输出：canonical refmap（对位 embeddium-refmap.json 实证的格式）：
#   {"mappings": {...}, "data": {"searge": {...}}}
#   类键 = 内部斜杠名 com/pixelonmetal/mixin/X
#   字段值 = srg:Ldesc;；方法值 = Lowner;srg(desc)ret；裸名键值按 mixin 查表形式生成。
import json, os, re, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TSRG = f"{ROOT}/mod/build/createMcpToSrg/output.tsrg"
SRC = f"{ROOT}/mod/src/main/java/com/pixelonmetal/mixin"
OUT = sys.argv[1] if len(sys.argv) > 1 else f"{ROOT}/mod/build/generated/refmap/pixelonmetal.mixins.refmap.json"

PRIM = {"int": "I", "long": "J", "float": "F", "double": "D", "boolean": "Z",
        "byte": "B", "char": "C", "short": "S", "void": "V"}

def load_tsrg(path):
    """cls -> {'fields':{m:s}, 'methods':{name:{desc:s}}}"""
    m = {}
    cls = None
    for line in open(path):
        if line.startswith("\t"):
            p = line.strip().split()
            if len(p) == 3:
                m[cls]["methods"].setdefault(p[0], {})[p[1]] = p[2]
            elif len(p) == 2:
                m[cls]["fields"][p[0]] = p[1]
        else:
            cls = line.split()[0]
            m[cls] = {"fields": {}, "methods": {}}
    return m

def imports_of(text):
    """simple -> fqn(slash)"""
    out = {}
    for fqn in re.findall(r'import\s+([\w.]+)\s*;', text):
        out[fqn.rsplit(".", 1)[-1]] = fqn.replace(".", "/")
    return out

def type_desc(t, imports):
    """源码类型串 → JVM desc；解析不了返回 None。"""
    t = t.strip()
    dims = 0
    while t.endswith("[]"):
        dims += 1; t = t[:-2].strip()
    t = re.sub(r'<.*>', '', t).strip()          # 泛型擦除
    if t in PRIM:
        base = PRIM[t]
    elif t in imports:
        base = "L" + imports[t] + ";"
    elif t in ("String", "CharSequence"):
        base = "Ljava/lang/String;" if t == "String" else "Ljava/lang/CharSequence;"
    elif t in ("Map", "List", "Set", "Collection", "Deque", "Queue", "Iterator", "Optional", "Supplier", "Function"):
        base = "Ljava/util/" + t.lower().replace("charsequence", "lang/CharSequence") + ";" if False else "Ljava/util/" + t + ";"
    elif "." in t:
        base = "L" + t.replace(".", "/") + ";"
    else:
        return None
    return "[" * dims + base

def cls_internal(path):
    return "com/pixelonmetal/mixin/" + os.path.relpath(path, SRC)[:-5].replace("\\", "/")

def find_owners(text, imports):
    """@Mixin 目标 internal 名列表。"""
    owners = []
    for mm in re.finditer(r'@Mixin\s*\((.*?)\)', text, re.S):
        body = mm.group(1)
        for s in re.findall(r'"([^"]+)"', body):
            if "/" in s or "." in s:
                owners.append(s.replace(".", "/"))
        for c in re.findall(r'([\w.$]+)\.class', body):
            owners.append(imports.get(c, c.replace(".", "/")))
    # 兜底：targets= 写在外层/多行场景
    if not owners:
        for mm in re.finditer(r'targets\s*=\s*\{?([^}]*)\}?', text):
            for s in re.findall(r'"([^"]+)"', mm.group(1)):
                owners.append(s.replace(".", "/"))
    return owners

def parse_lit(lit):
    """注解字面值 → (owner_or_None, name, desc_or_None, is_field_ref)。"""
    owner = None
    body = lit
    if body.startswith("L") and ";" in body:
        owner, body = body[1:].split(";", 1)
    if ":" in body:
        name, desc = body.split(":", 1)
        return owner, name, desc, True
    mm = re.match(r'([\w$<>]+)(\(.+)$', body)
    if mm:
        return owner, mm.group(1), mm.group(2), False
    return owner, body, None, False

def remap(tsrg, owner, name, desc):
    """owner methods/fields 查 srg：desc 精确 → 命中；裸名 → 全部候选同一 srg 才命中。"""
    t = tsrg.get(owner)
    if not t:
        return None
    if desc and desc.startswith("("):
        cand = t["methods"].get(name, {})
        if desc in cand:
            return cand[desc]
        return None
    if desc:
        return t["fields"].get(name)
    cand = t["methods"].get(name)
    if cand:
        vals = set(cand.values())
        if len(vals) == 1:
            return next(iter(vals))
        return None
    return t["fields"].get(name)

def emit_variants(entries, owner, name, desc, srg, is_field):
    """ReferenceMapper.remap 是单键精确查找——按 mixin 可能查询的全部键形发条目。
    字段形： name / name:desc / Lowner;name / Lowner;name:desc → srg[:desc]
    方法形： name / name(desc) / Lowner;name / Lowner;name(desc) → Lowner;srg[(desc)]"""
    if is_field:
        v_short = f"{srg}:{desc}" if desc else srg
        v_full = f"L{owner};{srg}:{desc}" if desc else f"L{owner};{srg}"
        entries[name] = v_short
        entries[f"L{owner};{name}"] = v_full
        if desc:
            entries[f"{name}:{desc}"] = v_short
            entries[f"L{owner};{name}:{desc}"] = v_full
    else:
        v = f"L{owner};{srg}{desc}" if desc else f"L{owner};{srg}"
        entries[name] = v
        entries[f"L{owner};{name}"] = v
        if desc:
            entries[f"{name}{desc}"] = v
            entries[f"L{owner};{name}{desc}"] = v

def main():
    tsrg = load_tsrg(TSRG)
    data = {}
    warn = []
    for root, _, files in os.walk(SRC):
        for fn in sorted(files):
            if not fn.endswith(".java"):
                continue
            path = os.path.join(root, fn)
            text = open(path).read()
            # 去注释，避免字面量误拾——单遍联合正则：行内 // 先于 /* 命中时
            # 按行注释处理（曾致 access/* 字样吞掉后续 @Inject，refmap 丢条目）
            clean = re.sub(r'//[^\n]*|/\*.*?\*/', '', text, flags=re.S)
            mixin = cls_internal(path)
            imports = imports_of(clean)
            owners = find_owners(clean, imports)
            entries = {}

            # ---- 注解字面值：method/target/from/to ----
            literals = re.findall(r'(?:method|target|from|to)\s*=\s*"([^"<][^"]*)"', clean)
            for arr in re.findall(r'(?:method|target|from|to)\s*=\s*\{([^}]*)\}', clean):
                literals += re.findall(r'"([^"]+)"', arr)
            for lit in literals:
                if lit.startswith("<") or "lambda$" in lit or "$" in lit.split("(")[0]:
                    continue
                owner, name, desc, is_field_lit = parse_lit(lit)
                if name.startswith("<"):
                    continue
                cands = [owner] if owner else owners
                resolved = False
                for o in cands:
                    srg = remap(tsrg, o, name, desc)
                    if srg:
                        is_field = is_field_lit or (
                            desc is None and name in tsrg.get(o, {}).get("fields", {})
                            and name not in tsrg.get(o, {}).get("methods", {}))
                        emit_variants(entries, o, name, desc, srg, is_field)
                        resolved = True
                        break
                if not resolved:
                    warn.append(f"{mixin}: literal unresolved: {lit}")

            # ---- @Invoker/@Accessor 成员（value= 或裸字符串形；mixin 体内对 MC 方法
            # 的直调经 invoker 桥，其 value 走 refmap 重映射通道） ----
            for im in re.finditer(r'@Invoker\s*\(\s*(?:value\s*=\s*)?"([^"]+)"', clean):
                lit = im.group(1)
                owner, name, desc, _ = parse_lit(lit)
                cands = [owner] if owner else owners
                for o in cands:
                    cand = tsrg.get(o, {}).get("methods", {}).get(name)
                    if cand:
                        for d, srg in cand.items():
                            if desc is None or desc == d:
                                emit_variants(entries, o, name, d, srg, False)
                        break
            for am in re.finditer(r'@Accessor\s*\(\s*(?:value\s*=\s*)?"([^"]+)"', clean):
                lit = am.group(1)
                owner, name, _, _ = parse_lit(lit)
                cands = [owner] if owner else owners
                for o in cands:
                    srg = tsrg.get(o, {}).get("fields", {}).get(name)
                    if srg:
                        emit_variants(entries, o, name, None, srg, True)
                        break

            # ---- @Shadow 字段/方法 ----
            for sm in re.finditer(r'@Shadow[^{;\n]*?\n?\s*((?:public|private|protected|static|final|\s)+)([\w.<>\[\]]+)\s+(\w+)\s*;', clean):
                tname = type_desc(sm.group(2), imports)
                nm = sm.group(3)
                for o in owners:
                    srg = tsrg.get(o, {}).get("fields", {}).get(nm)
                    if srg:
                        emit_variants(entries, o, nm, tname, srg, True)
                        break
            for sm in re.finditer(r'@Shadow[^{;\n]*?\n?\s*(?:public|private|protected|static|final|\s)+([\w.<>\[\]]+)\s+(\w+)\s*\(', clean):
                nm = sm.group(2)
                if nm in ("Shadow",):
                    continue
                for o in owners:
                    cand = tsrg.get(o, {}).get("methods", {}).get(nm)
                    if not cand:
                        continue
                    for d, srg in cand.items():
                        emit_variants(entries, o, nm, d, srg, False)
                    break

            if entries:
                data[mixin] = entries

    refmap = {"mappings": dict(data), "data": {"searge": data}}
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    json.dump(refmap, open(OUT, "w"), indent=2, sort_keys=True)
    n = sum(len(v) for v in data.values())
    print(f"refmap: {len(data)} mixin classes, {n} member entries -> {OUT}")
    for w in warn:
        print(f"  WARN {w}")

if __name__ == "__main__":
    main()
