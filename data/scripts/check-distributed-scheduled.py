#!/usr/bin/env python3
"""YDIZ-CONC-006 门禁 —— @Scheduled 定时任务必须保证集群单点执行。

背景：
  多节点部署下裸 @Scheduled 会在每个节点各跑一次，造成重复推送 / 重复扣减 /
  重复生成报表。规则给出三选一合规方式：
    1. @Scheduled + @DistributedScheduled(lockKey = "模块:任务名", leaseTime = N)
    2. @Scheduled + 方法体内 distributedLocker.tryLock(...)（抢不到直接 return）
    3. @Scheduled + 类级/方法级 @YdszDistributedLock(key = "...", waitTime = 0)
  另有豁免条款：节点本地探针（结果仅用于本节点决策）、幂等且重复执行无副作用、
  已由 ydsz-cronjob 引擎统一调度——但必须在方法 Javadoc 标注
  「YDIZ-CONC-006 豁免说明」及理由。

判定方式（先剥离注释，避免把注释里的 @Scheduled 当真实任务）：
  1. 定位真实 @Scheduled 行；
  2. 向下找方法签名，花括号匹配求方法体终点；
  3. 若「注解块 + 方法体」（剥离注释后）含上述任一注解或 tryLock 调用 → 合规；
  4. 否则检查紧邻上方的 Javadoc 是否含 "YDIZ-CONC-006" → 豁免；
  5. 两者皆无 → 裸任务，判红。

用法：
  python3 data/scripts/check-distributed-scheduled.py [--self-test] [--list]
退出码非 0 表示存在裸 @Scheduled 任务。
"""

from __future__ import annotations

import argparse
import os
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SKIP_DIRS = frozenset({"target", "backup_logs", "node_modules", "dist", ".git", ".idea"})

SCHED_RE = re.compile(r"@Scheduled\b")
SIG_RE = re.compile(
    r"\s*(?:public|protected|private)\s+(?:static\s+)?"
    r"[\w<>\[\],\s.?]+?\s+(\w+)\s*\("
)
COMPLIANT_MARKERS = ("@DistributedScheduled", "@YdszDistributedLock")
EXEMPTION_TAG = "YDIZ-CONC-006"


def strip_comments(lines: list[str]) -> list[str]:
    """移除注释内容但保留行数，确保行号与原文一致。"""
    out: list[str] = []
    in_block = False
    for ln in lines:
        res: list[str] = []
        i = 0
        n = len(ln)
        while i < n:
            if in_block:
                j = ln.find("*/", i)
                if j == -1:
                    i = n
                else:
                    in_block = False
                    i = j + 2
            else:
                b = ln.find("/*", i)
                l = ln.find("//", i)
                if l != -1 and (b == -1 or l < b):
                    res.append(ln[i:l])
                    i = n
                elif b != -1:
                    res.append(ln[i:b])
                    in_block = True
                    i = b + 2
                else:
                    res.append(ln[i:])
                    i = n
        out.append("".join(res))
    return out


def find_preceding_javadoc(lines: list[str], ann_line: int) -> tuple[int, int] | None:
    """返回紧邻 ann_line 上方的 Javadoc 起止行号（含），找不到返回 None。

    只认真正贴着注解块的 Javadoc：向上跳过注解行与空行后，必须命中一个以 */ 结尾的行。
    """
    k = ann_line - 1
    while k >= 0:
        s = lines[k].strip()
        if s == "" or s.startswith("@"):
            k -= 1
            continue
        break
    if k < 0 or not lines[k].strip().endswith("*/"):
        return None
    end = k
    s = k
    while s >= 0 and not lines[s].strip().startswith("/**"):
        t = lines[s].strip()
        if t.startswith("}") or t.startswith("class ") or t.startswith("public class"):
            return None
        s -= 1
    if s < 0:
        return None
    return (s, end)


def annotation_block_start(code: list[str], ann_line: int) -> int:
    """返回紧邻 ann_line 的注解块首行（向上连续的注解行）。"""
    s = ann_line
    while s > 0 and code[s - 1].strip().startswith("@"):
        s -= 1
    return s


def find_method_end(code: list[str], sig: int, limit: int) -> int:
    """从签名行开始做花括号匹配，返回方法体结束行号。"""
    depth = 0
    started = False
    for j in range(sig, min(len(code) - 1, limit) + 1):
        depth += code[j].count("{") - code[j].count("}")
        if "{" in code[j]:
            started = True
        if started and depth <= 0:
            return j
    return min(len(code) - 1, limit)


def method_name(code: list[str], sig: int) -> str:
    m = SIG_RE.match(code[sig])
    return m.group(1) if m else "<unknown>"


def scan_text(rel_path: str, text: str) -> tuple[list[tuple[int, str]], int]:
    """返回 ([(行号, 说明)], 任务总数)。"""
    lines = text.splitlines()
    code = strip_comments(lines)
    violations: list[tuple[int, str]] = []
    total = 0
    for i, ln in enumerate(code):
        if not SCHED_RE.search(ln):
            continue
        sig = None
        for j in range(i, min(len(code), i + 15)):
            if SIG_RE.match(code[j]):
                sig = j
                break
        if sig is None:
            continue
        total += 1
        end = find_method_end(code, sig, i + 300)
        start = annotation_block_start(code, i)
        code_window = "\n".join(code[start : end + 1])
        if any(marker in code_window for marker in COMPLIANT_MARKERS):
            continue
        if "tryLock(" in code_window:
            continue
        jd = find_preceding_javadoc(lines, i)
        if jd and EXEMPTION_TAG in "\n".join(lines[jd[0] : jd[1] + 1]):
            continue
        name = method_name(code, sig)
        violations.append((i + 1, f"{rel_path}:{i + 1} [{name}] 裸 @Scheduled"))
    return violations, total


def iter_java_files(root: Path):
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        p = dirpath.replace(os.sep, "/")
        if "src/test" in p or "src/main/java" not in p:
            continue
        for name in filenames:
            if name.endswith(".java"):
                yield Path(dirpath) / name


def scan_file(path: Path) -> tuple[list[tuple[int, str]], int]:
    try:
        text = path.read_text(encoding="utf-8", errors="ignore")
    except OSError:
        return [], 0
    rel = path.relative_to(REPO_ROOT).as_posix()
    return scan_text(rel, text)


def self_test() -> int:
    ok = True

    def case(name: str, cond: bool) -> None:
        nonlocal ok
        if not cond:
            print(f"SELF-TEST FAIL: {name}")
            ok = False

    bad = """
    @Scheduled(cron = "0 */10 * * * ?")
    public void syncUsers() {
      doSync();
    }
"""
    v, t = scan_text("Test.java", bad)
    case("裸任务判红", len(v) == 1 and t == 1)

    good_lock = """
    @Scheduled(cron = "0 */10 * * * ?")
    @DistributedScheduled(lockKey = "userinfo:sync-users", leaseTime = 540)
    public void syncUsers() {
      doSync();
    }
"""
    v, _ = scan_text("Test.java", good_lock)
    case("@DistributedScheduled 放行", len(v) == 0)

    good_trylock = """
    @Scheduled(fixedRate = 30000)
    public void push() {
      if (!locker.tryLock("push")) {
        return;
      }
      doPush();
    }
"""
    v, _ = scan_text("Test.java", good_trylock)
    case("tryLock 放行", len(v) == 0)

    good_ydsz = """
    @Scheduled(fixedRate = 30000)
    @YdszDistributedLock(key = "push", waitTime = 0)
    public void push() {
      doPush();
    }
"""
    v, _ = scan_text("Test.java", good_ydsz)
    case("@YdszDistributedLock 放行", len(v) == 0)

    good_exempt = """
    /**
     * 预热本节点缓存。
     *
     * <p><b>YDIZ-CONC-006 豁免说明</b>：节点本地探针，结果仅用于本节点决策，
     * 加锁会破坏局部可用性。
     */
    @Scheduled(cron = "0 0 2 * * ?")
    public void warmCache() {
      load();
    }
"""
    v, _ = scan_text("Test.java", good_exempt)
    case("Javadoc 豁免放行", len(v) == 0)

    comment_only = """
    // @Scheduled(cron = "0 */10 * * * ?") 反例，仅注释
    public void nothing() {
    }
"""
    v, t = scan_text("Test.java", comment_only)
    case("注释中的 @Scheduled 不误报", len(v) == 0 and t == 0)

    far_javadoc = """
    /**
     * 旧方法。
     * <p><b>YDIZ-CONC-006 豁免说明</b>：与下方任务无关
     */
    public void oldMethod() {
    }

    @Scheduled(fixedRate = 30000)
    public void newTask() {
      run();
    }
"""
    v, _ = scan_text("Test.java", far_javadoc)
    case("不毗邻的 Javadoc 不免责", len(v) == 1)

    if ok:
        print("SELF-TEST OK: 7 个用例全部通过（2 判红 + 5 放行）")
    return 0 if ok else 1


def main() -> int:
    parser = argparse.ArgumentParser(description="YDIZ-CONC-006 门禁")
    parser.add_argument("--self-test", action="store_true", help="运行内置自测用例")
    parser.add_argument("--list", action="store_true", help="列出全部 @Scheduled 任务")
    args = parser.parse_args()

    if args.self_test:
        return self_test()

    violations: list[tuple[int, str]] = []
    total = 0
    for path in iter_java_files(REPO_ROOT):
        v, t = scan_file(path)
        violations.extend(v)
        total += t

    if violations:
        print(f"发现 {len(violations)}/{total} 处裸 @Scheduled（YDIZ-CONC-006）：")
        for _, msg in violations:
            print(f"  - {msg}")
        print(
            "\n修复方式（三选一）：\n"
            '  1. 补双注解：@DistributedScheduled(lockKey = "{module}:{task-name}", leaseTime = N)\n'
            "  2. 方法体内加锁：if (!distributedLocker.tryLock(...)) { return; }\n"
            "  3. 属节点本地探针 / 幂等无副作用 / 已由 cronjob 调度 → 在方法 Javadoc 补\n"
            "     「YDIZ-CONC-006 豁免说明」并写明理由"
        )
        return 1

    print(f"OK: {total} 处 @Scheduled 均已合规（双注解 / tryLock / Javadoc 豁免）。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
