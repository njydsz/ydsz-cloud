#!/usr/bin/env python3
"""列出 Controller 内 catch 的类型与返回/抛出行为，用于评估是否可上移 advice。"""
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CATCH_RE = re.compile(r"\bcatch\s*\(([^)]*)\)\s*\{")

for p in ROOT.rglob("*Controller.java"):
    s = str(p).replace("\\", "/")
    if "/target/" in s or "/src/main/" not in s:
        continue
    lines = p.read_text(encoding="utf-8").splitlines()
    i = 0
    while i < len(lines):
        m = CATCH_RE.search(lines[i])
        if not m:
            i += 1
            continue
        depth = 1
        j = i + 1
        body = []
        while j < len(lines) and depth > 0:
            depth += lines[j].count("{") - lines[j].count("}")
            body.append(lines[j])
            j += 1
        bt = " ".join(b.strip() for b in body)
        print(f"{m.group(1).strip()}\t{s.split('src/main/java/')[-1]}:{i+1}\t{bt[:120]}")
        i = j
