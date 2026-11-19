"""Drop the two seed blocks whose tables were removed on 2026-11-19."""
from __future__ import annotations

import io
import re
from pathlib import Path

P = Path("oaiss-chain-backend/src/main/resources/db/migration/V2__seed_data.sql")
s = io.open(P, encoding="utf-8").read()

# Block 2: user_type_list (4 rows) — section header through its terminating semicolon
start = s.index("-- =============================================\n-- 2. 用户类型列表（4角色体系）")
end = s.index("-- =============================================\n-- 3. API权限")
s = s[:start] + s[end:]

# Block 3: entry_permission (11 rows)
start = s.index("-- =============================================\n-- 3. API权限")
end = s.index("-- =============================================\n-- 4. 账户权限定义")
s = s[:start] + s[end:]

# Update the header comment that advertises the removed relations
s = s.replace(
    "--   user -> user_type_list / account_permission_list / entry_permission",
    "--   user -> account_permission_list\n"
    "--   （user_type_list / entry_permission 于 2026-11-19 随死重切除移除："
    "两表零注入零写入）",
)

# Renumber the remaining section headers so they stay sequential
counter = {"n": 0}


def renumber(m: re.Match[str]) -> str:
    counter["n"] += 1
    return f"-- {counter['n']}. "


s = re.sub(r"^-- \d+\. ", renumber, s, flags=re.M)

io.open(P, "w", encoding="utf-8", newline="").write(s)
print("sections renumbered:", counter["n"])
print("remaining refs:",
      [t for t in ("user_type_list", "entry_permission", "report_review_history") if t in s])
