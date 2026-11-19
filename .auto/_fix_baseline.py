"""Remove assertions for the three dropped tables from verify-db-baseline.sh."""
from __future__ import annotations

import io
from pathlib import Path

P = Path("scripts/db/verify-db-baseline.sh")
BACKSLASH = chr(92)

lines = io.open(P, encoding="utf-8").read().splitlines(keepends=True)

out: list[str] = []
i = 0
removed = 0
while i < len(lines):
    line = lines[i]
    if line.startswith('check_table_present "report_review_history"'):
        i += 1
        removed += 1
        continue
    if line.startswith('check_unique_key "report_review_history"'):
        while i < len(lines) and lines[i].rstrip().endswith(BACKSLASH):
            i += 1
        i += 1
        removed += 1
        continue
    if line.startswith('check_column_absent "entry_permission"'):
        i += 1
        removed += 1
        continue
    out.append(line)
    i += 1

s = "".join(out)
s = s.replace(
    'echo "【组 4】三张新表的唯一键形态（判据 4）"',
    'echo "【组 4】新表的唯一键形态（判据 4）"',
)
io.open(P, "w", encoding="utf-8", newline="").write(s)
print("removed lines:", removed)
