"""Remove verified-orphan i18n leaf lines from both locale files.

Deliberately conservative: only leaf `key: 'value',` lines are dropped. No brace
or block structure is touched, so a namespace emptied by the prune stays a valid
(empty) object literal instead of risking a malformed file.
"""
from __future__ import annotations

import io
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
LOCALES = ROOT / "oaiss-chain-frontend" / "src" / "i18n" / "locales"

orphans = {
    line.strip()
    for line in (HERE / "_i18n_orphans.txt").read_text(encoding="utf-8").splitlines()
    if line.strip()
}


def prune(path: Path) -> tuple[int, int]:
    lines = io.open(path, encoding="utf-8").read().splitlines(keepends=True)
    stack: list[str] = []
    kept: list[str] = []
    removed = 0

    for line in lines:
        m_open = re.match(r"^(\s*)([A-Za-z0-9_]+):\s*\{\s*$", line)
        if m_open:
            stack.append(m_open.group(2))
            kept.append(line)
            continue

        if re.match(r"^(\s*)\},?\s*$", line):
            if stack:
                stack.pop()
            kept.append(line)
            continue

        m_leaf = re.match(r"^\s*([A-Za-z0-9_]+):\s*['\"`]", line)
        if m_leaf and stack:
            key = ".".join(stack + [m_leaf.group(1)])
            if key in orphans:
                removed += 1
                continue

        kept.append(line)

    io.open(path, "w", encoding="utf-8", newline="").write("".join(kept))
    return removed, len(kept)


def count_keys(path: Path) -> int:
    return sum(
        1
        for line in io.open(path, encoding="utf-8")
        if re.match(r"^\s*[A-Za-z0-9_]+:\s*['\"`]", line)
    )


def main() -> None:
    for name in ("zh-CN.ts", "en-US.ts"):
        p = LOCALES / name
        before = count_keys(p)
        removed, _ = prune(p)
        after = count_keys(p)
        print(f"{name}: {before} -> {after} (removed {removed})")

    zh = count_keys(LOCALES / "zh-CN.ts")
    en = count_keys(LOCALES / "en-US.ts")
    if zh != en:
        raise SystemExit(f"FAIL asymmetry: zh={zh} en={en}")
    print(f"OK symmetric at {zh}")


if __name__ == "__main__":
    main()
