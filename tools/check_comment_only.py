#!/usr/bin/env python3
"""校验"只动了注释"：把 HEAD 版与工作区版的 .kt 去掉注释与空行后逐字比较。

用法：python3 tools/check_comment_only.py [文件...]   （不给文件 = 对比所有已修改的 .kt）
任何代码 token 被改动都会报出来（保证子代理只删注释）。
"""
import re
import subprocess
import sys

BLOCK = re.compile(r"/\*.*?\*/", re.S)


def strip_comments(text: str) -> str:
    text = BLOCK.sub("", text)                      # /* ... */ 与 KDoc
    out = []
    for line in text.splitlines():
        for i, ch in enumerate(line):
            if line.startswith("//", i):
                line = line[:i]
                break
        line = line.strip()
        if line:
            out.append(line)
    return "\n".join(out)


def changed_kt_files() -> list[str]:
    out = subprocess.run(["git", "diff", "--name-only", "HEAD"], capture_output=True, text=True, check=True).stdout
    return [f for f in out.split() if f.endswith(".kt")]


def main() -> int:
    files = sys.argv[1:] or changed_kt_files()
    bad = 0
    for f in files:
        old = subprocess.run(["git", "show", f"HEAD:{f}"], capture_output=True, text=True)
        if old.returncode != 0:
            print(f"[新文件] {f}")
            continue
        try:
            new = open(f, encoding="utf-8").read()
        except FileNotFoundError:
            print(f"[已删除] {f}")
            continue
        a, b = strip_comments(old.stdout), strip_comments(new)
        if a != b:
            bad += 1
            print(f"✗ {f} —— 代码（非注释）有差异")
            al, bl = a.splitlines(), b.splitlines()
            import difflib
            for line in list(difflib.unified_diff(al, bl, "HEAD", "工作区", lineterm="", n=1))[:40]:
                print("   " + line)
        else:
            print(f"✓ {f}")
    print(f"\n{len(files)} 个文件，{bad} 个代码有改动")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
