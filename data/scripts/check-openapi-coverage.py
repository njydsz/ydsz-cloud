#!/usr/bin/env python3
"""OpenAPI 注解覆盖棘轮门禁。

背景：
  接口文档由 springdoc 从注解生成，缺少 `@Operation` 的端点在 Knife4j / OpenAPI
  里没有说明与响应示例，前端契约生成也拿不到语义信息。
  实测存在 4 个 Controller 共 31 个端点缺 `@Operation`（RulePack / RuleAdmin /
  AgentDefinition / DagWorkflow）。

判定（棘轮式，只判新增）：
  - 扫描所有 `*Controller.java`（src/main）
  - 统计每个文件的 HTTP mapping 数与 `@Operation` 数
  - 缺口 = max(0, mapping 数 - operation 数)；缺口上涨即判红
  - 健康检查类端点（/ping /health /ready 等）豁免

baseline 文件：data/openapi-coverage-baseline.json
  格式：{ "<相对路径>": <历史缺口数> }
  规则：条目值只允许下降；新增缺口直接判红。

用法：
  python3 data/scripts/check-openapi-coverage.py                # 门禁
  python3 data/scripts/check-openapi-coverage.py --update-baseline
  python3 data/scripts/check-openapi-coverage.py --list
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SKIP = {"target", "backup_logs", "node_modules", ".git"}
BASELINE_PATH = REPO_ROOT / "data" / "openapi-coverage-baseline.json"

HTTP_MAPPING_RE = re.compile(r"@(Get|Post|Put|Delete|Patch)Mapping\b")
OPERATION_RE = re.compile(r"@Operation\s*\(")
CONTROLLER_RE = re.compile(r"@(?:Rest)?Controller\b")
PUBLIC_HINTS = ("/ping", "/health", "/healthz", "/ready", "/live", "/metrics")


def iter_controllers(root: Path):
    for dirpath, dirnames, filenames in root.walk(top_down=True):
        dirnames[:] = [d for d in dirnames if d not in SKIP]
        norm = dirpath.as_posix()
        if "/src/test/" in norm or "/src/main/" not in norm:
            continue
        for name in filenames:
            if name.endswith("Controller.java"):
                yield dirpath / name


def file_gap(path: Path) -> int:
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return 0
    if not CONTROLLER_RE.search(text):
        return 0
    mappings = len(HTTP_MAPPING_RE.findall(text))
    ops = len(OPERATION_RE.findall(text))
    # 公开健康检查端点无需文档
    public = sum(
        1 for m in re.finditer(r'@(?:Get|Post|Put|Delete|Patch)Mapping\(\s*"([^"]+)"', text)
        if any(h in m.group(1) for h in PUBLIC_HINTS)
    )
    return max(0, mappings - public - ops)


def scan(root: Path) -> dict:
    gaps = {}
    for p in iter_controllers(root):
        g = file_gap(p)
        if g > 0:
            gaps[str(p.relative_to(root)).replace(os.sep, "/")] = g
    return gaps


def main() -> int:
    parser = argparse.ArgumentParser(description="OpenAPI 注解覆盖棘轮门禁")
    parser.add_argument("--update-baseline", action="store_true")
    parser.add_argument("--list", action="store_true")
    args = parser.parse_args()

    current = scan(REPO_ROOT)
    total = sum(current.values())

    if args.update_baseline:
        BASELINE_PATH.write_text(
            json.dumps(
                {
                    "_comment": "OpenAPI 缺口基线：键=Controller 相对路径，值=缺失 @Operation 数。只允许下降。",
                    **dict(sorted(current.items())),
                },
                ensure_ascii=False,
                indent=2,
            )
            + "\n",
            encoding="utf-8",
        )
        print(f"基线已更新：{total} 处缺口，涉及 {len(current)} 个文件")
        return 0

    if args.list:
        print(f"当前缺口：{total} 处 / {len(current)} 个文件")
        for f, g in sorted(current.items(), key=lambda x: -x[1]):
            print(f"  {g:>3}  {f}")
        return 0

    if not BASELINE_PATH.exists():
        print("ERROR: 基线不存在，请先执行 --update-baseline", file=sys.stderr)
        return 2

    baseline = json.loads(BASELINE_PATH.read_text(encoding="utf-8"))
    baseline.pop("_comment", None)

    offenders = []
    for f, g in current.items():
        before = baseline.get(f, 0)
        if g > before:
            offenders.append((f, before, g))

    if offenders:
        print("FAIL: 以下 Controller 的 @Operation 缺口上涨：", file=sys.stderr)
        for f, b, g in sorted(offenders, key=lambda x: -(x[2] - x[1])):
            print(f"  {f}: {b} → {g}（+{g - b}）", file=sys.stderr)
        print("\n处理方式：为缺失端点补充 @Operation(summary=..., description=...)。",
              file=sys.stderr)
        return 1

    print(f"OK: 无新增 OpenAPI 缺口（当前 {total} 处 / {len(current)} 文件，"
          f"基线 {sum(baseline.values())} 处）。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
