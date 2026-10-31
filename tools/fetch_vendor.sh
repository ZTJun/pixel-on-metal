#!/usr/bin/env bash
# 按 tools/vendor.lock 复现 vendor/ 源码快照（浅克隆到精确 SHA）。
# 用法: tools/fetch_vendor.sh [name ...]（无参数 = 全部）
set -euo pipefail
cd "$(dirname "$0")/.."
want=("${@:-}")
while IFS='|' read -r name url branch sha; do
  [[ "$name" =~ ^#|^$ ]] && continue
  if [[ ${#want[@]} -gt 0 && ! " ${want[*]} " =~ " ${name} " ]]; then continue; fi
  dir="vendor/$name"
  if [[ -d "$dir/.git" ]]; then
    cur=$(git -C "$dir" rev-parse HEAD 2>/dev/null || echo "?")
    if [[ "$cur" == "$sha" ]]; then echo "ok    $name @ $sha"; continue; fi
    echo "refetch $name ($cur -> $sha)"; rm -rf "$dir"
  elif [[ -d "$dir" ]]; then
    echo "skip  $name (exists, not a git repo)"; continue
  fi
  mkdir -p "$dir"
  git -C "$dir" init -q
  git -C "$dir" remote add origin "$url"
  git -C "$dir" fetch -q --depth 1 origin "$sha"
  git -C "$dir" checkout -q FETCH_HEAD
  echo "done  $name @ $sha"
done < tools/vendor.lock
